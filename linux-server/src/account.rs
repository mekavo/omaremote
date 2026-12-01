//! Linux-account authentication through a private, same-user PAM broker.
use crate::{linux_account, state_paths};
use serde_json::{json, Value};
use std::{
    fs,
    io::{self, Read, Write},
    os::unix::fs::MetadataExt,
    path::Path,
    sync::{Mutex, OnceLock, TryLockError},
    time::{Duration, Instant},
};

pub enum LoginError {
    NotConfigured,
    Rejected,
    Busy,
    InProgress,
    Unavailable,
}
struct Attempts {
    start: Instant,
    count: u8,
}
static BROKER_REQUEST: Mutex<()> = Mutex::new(());
static ATTEMPTS: OnceLock<Mutex<Attempts>> = OnceLock::new();

fn socket(state: &Path) -> io::Result<std::path::PathBuf> {
    let directory = state.join("auth");
    state_paths::validate_state_directory(&directory)?;
    if fs::symlink_metadata(&directory)?.mode() & 0o777 != 0o700 {
        return Err(io::Error::other("invalid authentication directory"));
    }
    let path = directory.join("control.sock");
    let info = fs::symlink_metadata(&path)?;
    use std::os::unix::fs::FileTypeExt;
    if !info.file_type().is_socket()
        || info.uid() != state_paths::current_uid()?
        || info.mode() & 0o777 != 0o600
    {
        return Err(io::Error::other("invalid authentication socket"));
    }
    Ok(path)
}
pub fn status(account_path: &Path) -> io::Result<Value> {
    let state = account_path
        .parent()
        .ok_or_else(|| io::Error::other("missing state"))?;
    Ok(
        json!({"ok":true,"configured":socket(state).is_ok(),"username":linux_account::username()?,"method":"linux-pam"}),
    )
}
pub fn login(account_path: &Path, username: &str, password: &str) -> Result<(), LoginError> {
    // The broker handles one request at a time. Reject overlap before opening
    // its socket, so the read deadline covers only this request's PAM work.
    let _broker_request = BROKER_REQUEST.try_lock().map_err(|error| match error {
        TryLockError::WouldBlock => LoginError::InProgress,
        TryLockError::Poisoned(_) => LoginError::Unavailable,
    })?;
    let gate = ATTEMPTS.get_or_init(|| {
        Mutex::new(Attempts {
            start: Instant::now(),
            count: 0,
        })
    });
    {
        let mut attempts = gate.lock().map_err(|_| LoginError::Unavailable)?;
        if attempts.start.elapsed() >= Duration::from_secs(60) {
            attempts.start = Instant::now();
            attempts.count = 0;
        }
        if attempts.count >= 5 {
            eprintln!("linux_sign_in: request rate limited");
            return Err(LoginError::Busy);
        }
        attempts.count += 1;
    }
    if username != linux_account::username().map_err(|_| LoginError::Unavailable)?
        || password.is_empty()
        || password.len() > 1024
        || password.contains('\0')
    {
        eprintln!("linux_sign_in: invalid account request");
        return Err(LoginError::Rejected);
    }
    let state = account_path.parent().ok_or(LoginError::Unavailable)?;
    let path = socket(state).map_err(|error| {
        if error.kind() == io::ErrorKind::NotFound {
            LoginError::NotConfigured
        } else {
            LoginError::Unavailable
        }
    })?;
    let mut stream =
        crate::connections::connect_local(&path).map_err(|_| LoginError::Unavailable)?;
    stream
        .set_read_timeout(Some(Duration::from_secs(10)))
        .map_err(|_| LoginError::Unavailable)?;
    stream
        .set_write_timeout(Some(Duration::from_secs(2)))
        .map_err(|_| LoginError::Unavailable)?;
    let mut request = serde_json::to_vec(&json!({"username":username,"password":password}))
        .map_err(|_| LoginError::Rejected)?;
    request.push(b'\n');
    if request.len() > 4096 {
        return Err(LoginError::Rejected);
    }
    let written = stream.write_all(&request);
    request.fill(0);
    written.map_err(|_| LoginError::Unavailable)?;
    let mut bytes = Vec::new();
    stream
        .take(1025)
        .read_to_end(&mut bytes)
        .map_err(|_| LoginError::Unavailable)?;
    if bytes.len() > 1024 {
        return Err(LoginError::Unavailable);
    }
    let value: Value = serde_json::from_slice(&bytes).map_err(|_| LoginError::Unavailable)?;
    if value["ok"] == true {
        // Successful Linux authentication must not throttle normal reconnects.
        gate.lock().map_err(|_| LoginError::Unavailable)?.count = 0;
        Ok(())
    } else {
        match value["error"].as_str() {
            Some("rejected") => {
                eprintln!("linux_sign_in: PAM rejected");
                Err(LoginError::Rejected)
            }
            Some("busy") => {
                eprintln!("linux_sign_in: broker rate limited");
                Err(LoginError::Busy)
            }
            _ => Err(LoginError::Unavailable),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::{fs::PermissionsExt, net::UnixListener};
    #[test]
    fn private_socket_success_and_wrong_uid_name_fail_closed() {
        let root =
            std::env::temp_dir().join(format!("omaremote-auth-client-{}", std::process::id()));
        fs::create_dir(&root).unwrap();
        let auth = root.join("auth");
        fs::create_dir(&auth).unwrap();
        fs::set_permissions(&auth, fs::Permissions::from_mode(0o700)).unwrap();
        let path = auth.join("control.sock");
        let listener = UnixListener::bind(&path).unwrap();
        fs::set_permissions(&path, fs::Permissions::from_mode(0o600)).unwrap();
        let username = linux_account::username().unwrap();
        let expected = username.clone();
        let worker = std::thread::spawn(move || {
            let (mut stream, _) = listener.accept().unwrap();
            stream
                .set_read_timeout(Some(Duration::from_secs(2)))
                .unwrap();
            let mut body = Vec::new();
            loop {
                let mut byte = [0];
                stream.read_exact(&mut byte).unwrap();
                if byte[0] == b'\n' {
                    break;
                }
                body.push(byte[0]);
                assert!(body.len() < 4096);
            }
            let value: Value = serde_json::from_slice(&body).unwrap();
            assert_eq!(value["username"], expected);
            assert_eq!(value["password"], "synthetic fixture password");
            stream.write_all(b"{\"ok\":true}\n").unwrap();
        });
        let account_path = root.join("account.json");
        assert_eq!(status(&account_path).unwrap()["method"], "linux-pam");
        {
            let _pending = BROKER_REQUEST.lock().unwrap();
            for _ in 0..5 {
                assert!(matches!(
                    login(&account_path, &username, "synthetic fixture password"),
                    Err(LoginError::InProgress)
                ));
            }
        }
        assert!(login(&account_path, &username, "synthetic fixture password").is_ok());
        worker.join().unwrap();
        assert!(matches!(
            login(&account_path, "other-user", "synthetic fixture password"),
            Err(LoginError::Rejected)
        ));
        fs::set_permissions(&path, fs::Permissions::from_mode(0o666)).unwrap();
        assert!(socket(&root).is_err());
        fs::remove_dir_all(root).unwrap();
    }
}
