use crate::state_paths;
use rustls::{
    pki_types::{pem::PemObject, CertificateDer, PrivateKeyDer},
    ServerConfig,
};
use std::os::unix::fs::OpenOptionsExt;

pub fn fingerprint(cert: &Path) -> io::Result<String> {
    let output = std::process::Command::new("openssl")
        .args(["x509", "-noout", "-fingerprint", "-sha256", "-in"])
        .arg(cert)
        .output()?;
    if !output.status.success() {
        return Err(io::Error::other("cannot read TLS fingerprint"));
    }
    let text = String::from_utf8_lossy(&output.stdout);
    let fingerprint = text
        .split_once('=')
        .map(|(_, value)| value.trim().to_owned())
        .ok_or_else(|| io::Error::other("invalid TLS fingerprint"))?;
    Ok(fingerprint)
}
use std::{fs, io, path::Path, sync::Arc};

pub fn load(cert: &Path, key: &Path) -> io::Result<Arc<ServerConfig>> {
    state_paths::validate_parent_chain(cert)?;
    state_paths::validate_parent_chain(key)?;
    let cert_file = fs::OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK | libc::O_NOCTTY)
        .open(cert)?;
    state_paths::validate_public_file(&cert_file, "invalid TLS certificate file")?;
    let file = fs::OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK | libc::O_NOCTTY)
        .open(key)?;
    state_paths::validate_private_file(&file, true, "TLS key must be owner-only 0600")?;
    let key = PrivateKeyDer::from_pem_reader(file)
        .map_err(|_| io::Error::other("invalid TLS private key"))?;
    let chain: Vec<_> = CertificateDer::pem_reader_iter(cert_file)
        .collect::<Result<_, _>>()
        .map_err(|_| io::Error::other("invalid TLS certificate"))?;
    let config = ServerConfig::builder()
        .with_no_client_auth()
        .with_single_cert(chain, key)
        .map_err(|_| io::Error::other("TLS certificate/key mismatch"))?;
    Ok(Arc::new(config))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::PermissionsExt;
    use std::{
        io::{Read, Write},
        net::{TcpListener, TcpStream},
        process::Command,
        thread,
        time::{Duration, SystemTime, UNIX_EPOCH},
    };

    #[test]
    fn trusted_identity_connects_and_untrusted_identity_rejects() {
        let dir = std::env::temp_dir().join(format!(
            "omaremote-tls-{}-{}",
            std::process::id(),
            SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        fs::create_dir(&dir).unwrap();
        let cert = dir.join("cert.pem");
        let key = dir.join("key.pem");
        assert!(Command::new("openssl")
            .args([
                "req",
                "-x509",
                "-newkey",
                "ec",
                "-pkeyopt",
                "ec_paramgen_curve:P-256",
                "-nodes",
                "-days",
                "1",
                "-subj",
                "/CN=localhost",
                "-addext",
                "subjectAltName=DNS:localhost",
                "-addext",
                "basicConstraints=critical,CA:FALSE",
                "-keyout"
            ])
            .arg(&key)
            .arg("-out")
            .arg(&cert)
            .output()
            .unwrap()
            .status
            .success());
        let fifo = dir.join("fifo.pem");
        assert!(Command::new("mkfifo")
            .arg(&fifo)
            .status()
            .unwrap()
            .success());
        assert!(load(&fifo, &key).is_err());
        assert!(load(&cert, &fifo).is_err());
        fs::remove_file(fifo).unwrap();
        let server_config = load(&cert, &key).unwrap();
        for trusted in [true, false] {
            let listener = TcpListener::bind("127.0.0.1:0").unwrap();
            let addr = listener.local_addr().unwrap();
            let config = Arc::clone(&server_config);
            let server = thread::spawn(move || {
                let (socket, _) = listener.accept().unwrap();
                socket
                    .set_read_timeout(Some(Duration::from_secs(5)))
                    .unwrap();
                socket
                    .set_write_timeout(Some(Duration::from_secs(5)))
                    .unwrap();
                let mut stream = rustls::StreamOwned::new(
                    rustls::ServerConnection::new(config).unwrap(),
                    socket,
                );
                let mut bytes = [0; 4];
                let read = stream.read_exact(&mut bytes);
                if trusted {
                    read.unwrap();
                    assert_eq!(&bytes, b"ping");
                    stream.write_all(b"pong").unwrap();
                } else {
                    assert!(read.is_err());
                }
            });
            let mut roots = rustls::RootCertStore::empty();
            if trusted {
                roots
                    .add(CertificateDer::from_pem_file(&cert).unwrap())
                    .unwrap();
            }
            let client_config = rustls::ClientConfig::builder()
                .with_root_certificates(roots)
                .with_no_client_auth();
            let socket = TcpStream::connect(addr).unwrap();
            socket
                .set_read_timeout(Some(Duration::from_secs(5)))
                .unwrap();
            let connection = rustls::ClientConnection::new(
                Arc::new(client_config),
                "localhost".try_into().unwrap(),
            )
            .unwrap();
            let mut stream = rustls::StreamOwned::new(connection, socket);
            let result = stream.write_all(b"ping");
            if trusted {
                result.unwrap();
                let mut bytes = [0; 4];
                stream.read_exact(&mut bytes).unwrap();
                assert_eq!(&bytes, b"pong");
            } else {
                assert!(result.is_err());
            }
            server.join().unwrap();
        }
        assert_eq!(
            fs::metadata(&key).unwrap().permissions().mode() & 0o777,
            0o600
        );
        fs::remove_file(key).unwrap();
        fs::remove_file(cert).unwrap();
        fs::remove_dir(dir).unwrap();
    }
}
