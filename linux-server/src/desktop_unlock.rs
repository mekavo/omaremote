//! Password delivery to the native locker's private adapter. This module never
//! unlocks the compositor itself: the locker must complete its own PAM flow.
use crate::state_paths;
use serde_json::{json, Value};
use std::fs;
use std::io::{self, Read, Write};
use std::os::fd::AsRawFd;
use std::os::unix::fs::{DirBuilderExt, FileTypeExt, MetadataExt, PermissionsExt};
use std::os::unix::net::UnixStream;
use std::path::{Path, PathBuf};
use std::time::{Duration, Instant};

fn failure() -> io::Error {
    io::Error::other("native desktop authentication unavailable")
}

pub fn directory(state: &Path, create: bool) -> io::Result<PathBuf> {
    state_paths::validate_state_directory(state)?;
    let path = state.join("desktop");
    if create {
        match fs::DirBuilder::new().mode(0o700).create(&path) {
            Ok(()) => (),
            Err(error) if error.kind() == io::ErrorKind::AlreadyExists => (),
            Err(error) => return Err(error),
        }
    }
    state_paths::validate_state_directory(&path)?;
    if fs::symlink_metadata(&path)?.mode() & 0o777 != 0o700 {
        return Err(failure());
    }
    Ok(path)
}

fn named_socket_path(state: &Path, secure: bool, name: &str) -> io::Result<PathBuf> {
    let path = directory(state, false)?.join(name);
    let info = fs::symlink_metadata(&path)?;
    if !info.file_type().is_socket() || info.uid() != state_paths::current_uid()? {
        return Err(failure());
    }
    if secure {
        fs::set_permissions(&path, fs::Permissions::from_mode(0o600))?;
    }
    if fs::symlink_metadata(&path)?.mode() & 0o777 != 0o600 {
        return Err(failure());
    }
    Ok(path)
}

fn socket_path(state: &Path, secure: bool) -> io::Result<PathBuf> {
    named_socket_path(state, secure, "unlock.sock")
}
pub fn secure_private_auth_socket(state: &Path) -> io::Result<()> {
    named_socket_path(state, true, "private-auth.sock").map(|_| ())
}
pub fn secure_socket(state: &Path) -> io::Result<()> {
    socket_path(state, true).map(|_| ())
}
pub fn available(state: &Path) -> bool {
    socket_path(state, false).is_ok()
}

fn verify_peer(stream: &UnixStream) -> io::Result<()> {
    let mut peer = libc::ucred {
        pid: 0,
        uid: 0,
        gid: 0,
    };
    let mut size = std::mem::size_of::<libc::ucred>() as libc::socklen_t;
    // The descriptor and correctly sized writable credentials remain valid
    // throughout this synchronous call. Trust is limited to the desktop UID.
    let result = unsafe {
        libc::getsockopt(
            stream.as_raw_fd(),
            libc::SOL_SOCKET,
            libc::SO_PEERCRED,
            (&mut peer as *mut libc::ucred).cast(),
            &mut size,
        )
    };
    if result != 0
        || size as usize != std::mem::size_of::<libc::ucred>()
        || peer.uid != state_paths::current_uid()?
    {
        return Err(failure());
    }
    Ok(())
}

pub fn request(state: &Path, username: &str, password: &str) -> io::Result<()> {
    if username.is_empty()
        || username.len() > 64
        || password.is_empty()
        || password.len() > 1024
        || password.contains('\0')
    {
        return Err(failure());
    }
    let mut stream = crate::connections::connect_local(&socket_path(state, false)?)?;
    verify_peer(&stream)?;
    let mut nonce_bytes = [0u8; 24];
    fs::File::open("/dev/urandom")?.read_exact(&mut nonce_bytes)?;
    let nonce: String = nonce_bytes
        .iter()
        .map(|byte| format!("{byte:02x}"))
        .collect();
    // ASCII framing lets the adapter enforce a size limit before parsing, even
    // when a Unicode password is fragmented across arbitrary socket reads.
    let password_hex: String = password
        .as_bytes()
        .iter()
        .map(|byte| format!("{byte:02x}"))
        .collect();
    let mut bytes = serde_json::to_vec(
        &json!({"protocol":1,"nonce":nonce,"username":username,"password_hex":password_hex}),
    )?;
    bytes.push(b'\n');
    if bytes.len() > 4096 {
        return Err(failure());
    }
    stream.set_write_timeout(Some(Duration::from_secs(2)))?;
    let written = stream.write_all(&bytes);
    bytes.fill(0);
    written.map_err(|_| failure())?;
    let deadline = Instant::now() + Duration::from_secs(9);
    let mut response = Vec::new();
    loop {
        let remaining = deadline
            .checked_duration_since(Instant::now())
            .filter(|v| !v.is_zero())
            .ok_or_else(|| {
                io::Error::new(
                    io::ErrorKind::TimedOut,
                    "native desktop authentication timed out",
                )
            })?;
        stream.set_read_timeout(Some(remaining))?;
        let mut chunk = [0; 1024];
        let count = stream.read(&mut chunk).map_err(|error| {
            if matches!(
                error.kind(),
                io::ErrorKind::WouldBlock | io::ErrorKind::TimedOut
            ) {
                io::Error::new(
                    io::ErrorKind::TimedOut,
                    "native desktop authentication timed out",
                )
            } else {
                failure()
            }
        })?;
        if count == 0 || response.len() + count > 1024 {
            return Err(failure());
        }
        response.extend_from_slice(&chunk[..count]);
        if let Some(end) = response.iter().position(|v| *v == b'\n') {
            if end + 1 != response.len() {
                return Err(failure());
            }
            let value: Value = serde_json::from_slice(&response[..end]).map_err(|_| failure())?;
            if value["protocol"] != 1 || value["nonce"] != nonce {
                return Err(failure());
            }
            if value["ok"] != true {
                return Err(match value["error"].as_str() {
                    Some("rejected") => io::Error::new(
                        io::ErrorKind::PermissionDenied,
                        "native desktop authentication rejected",
                    ),
                    Some("timeout") => io::Error::new(
                        io::ErrorKind::TimedOut,
                        "native desktop authentication timed out",
                    ),
                    _ => failure(),
                });
            }
            return Ok(());
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::net::UnixListener;

    #[test]
    fn private_native_channel_binds_reply_and_preserves_unicode_password() {
        for (index, response) in ["ok", "wrong-nonce", "rejected", "oversized", "truncated"]
            .iter()
            .enumerate()
        {
            let root = std::env::temp_dir()
                .join(format!("omaremote-unlock-{}-{index}", std::process::id()));
            state_paths::ensure_state_directory(&root).unwrap();
            let desktop = directory(&root, true).unwrap();
            let listener = UnixListener::bind(desktop.join("unlock.sock")).unwrap();
            secure_socket(&root).unwrap();
            let mode = response.to_string();
            let worker = std::thread::spawn(move || {
                let (mut socket, _) = listener.accept().unwrap();
                socket
                    .set_read_timeout(Some(Duration::from_secs(2)))
                    .unwrap();
                let mut request = Vec::new();
                loop {
                    let mut b = [0];
                    socket.read_exact(&mut b).unwrap();
                    if b[0] == b'\n' {
                        break;
                    }
                    request.push(b[0]);
                    assert!(request.len() <= 4096);
                }
                let value: Value = serde_json::from_slice(&request).unwrap();
                assert_eq!(
                    value["password_hex"],
                    "synthetic café Ω"
                        .as_bytes()
                        .iter()
                        .map(|b| format!("{b:02x}"))
                        .collect::<String>()
                );
                let bytes = match mode.as_str() {
                    "oversized" => vec![b'x';1025],
                    "truncated" => b"{\"ok\":true}".to_vec(),
                    _ => format!("{}\n", json!({"protocol":1,"nonce":if mode=="wrong-nonce" {json!("bad")} else {value["nonce"].clone()},"ok":mode=="ok"})).into_bytes(),
                };
                let _ = socket.write_all(&bytes);
            });
            assert_eq!(
                request(&root, "fixture", "synthetic café Ω").is_ok(),
                *response == "ok"
            );
            worker.join().unwrap();
            fs::remove_dir_all(root).unwrap();
        }
    }

    #[test]
    fn unsafe_adapter_paths_and_non_sockets_are_rejected() {
        let root =
            std::env::temp_dir().join(format!("omaremote-unlock-path-{}", std::process::id()));
        state_paths::ensure_state_directory(&root).unwrap();
        let desktop = directory(&root, true).unwrap();
        fs::write(desktop.join("unlock.sock"), b"not socket").unwrap();
        assert!(!available(&root));
        assert!(secure_socket(&root).is_err());
        fs::set_permissions(&desktop, fs::Permissions::from_mode(0o755)).unwrap();
        assert!(directory(&root, false).is_err());
        fs::remove_dir_all(root).unwrap();
    }
}
