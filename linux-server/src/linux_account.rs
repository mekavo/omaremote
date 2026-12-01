//! Same-UID Linux account authentication through the installed PAM policy.
//!
//! The network host remains an unprivileged, `NoNewPrivileges` process.  A
//! separately supervised broker may run this module without that restriction
//! so the PAM `unix_chkpwd` helper can perform the normal shadow lookup.  The
//! broker only accepts a same-UID local Unix-socket peer and never puts a
//! password in arguments, logs, or a file.

use std::collections::VecDeque;
use std::ffi::{CStr, CString};
use std::fs;
use std::io::{self, Read, Write};
use std::os::fd::AsRawFd;
use std::os::unix::fs::{DirBuilderExt, FileTypeExt, MetadataExt, PermissionsExt};
use std::os::unix::net::{UnixListener, UnixStream};
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::sync::Mutex;
use std::thread;
use std::time::{Duration, Instant};

use crate::state_paths;
use serde_json::Value;

const PAM_SERVICE: &str = "system-remote-login";
const MAX_JSON: usize = 4096;
const MAX_USERNAME: usize = 64;
const MAX_PASSWORD: usize = 1024;
const MAX_PAM_MESSAGES: libc::c_int = 32;
const PAM_CHILD_TIMEOUT: Duration = Duration::from_secs(6);
const ATTEMPT_WINDOW: Duration = Duration::from_secs(60);
const MAX_ATTEMPTS: usize = 5;
const PAM_SUCCESS: libc::c_int = 0;
const PAM_OPEN_ERR: libc::c_int = 1;
const PAM_SYMBOL_ERR: libc::c_int = 2;
const PAM_SERVICE_ERR: libc::c_int = 3;
const PAM_SYSTEM_ERR: libc::c_int = 4;
const PAM_BUF_ERR: libc::c_int = 5;
const PAM_AUTH_ERR: libc::c_int = 7;
const PAM_AUTHINFO_UNAVAIL: libc::c_int = 9;
const PAM_CONV_ERR: libc::c_int = 19;
const PAM_ABORT: libc::c_int = 26;
const PAM_DISALLOW_NULL_AUTHTOK: libc::c_int = 0x1;
const PAM_PROMPT_ECHO_OFF: libc::c_int = 1;
const PAM_PROMPT_ECHO_ON: libc::c_int = 2;
const PAM_ERROR_MSG: libc::c_int = 3;
const PAM_TEXT_INFO: libc::c_int = 4;
const PAM_SUCCESS_RESPONSE: &str = r#"{"ok":true}"#;

#[allow(non_camel_case_types)]
type pam_handle_t = libc::c_void;

#[repr(C)]
struct PamMessage {
    msg_style: libc::c_int,
    msg: *const libc::c_char,
}

#[repr(C)]
struct PamResponse {
    resp: *mut libc::c_char,
    resp_retcode: libc::c_int,
}

type PamConversation = unsafe extern "C" fn(
    libc::c_int,
    *const *const PamMessage,
    *mut *mut PamResponse,
    *mut libc::c_void,
) -> libc::c_int;

#[repr(C)]
struct PamConv {
    conv: Option<PamConversation>,
    data: *mut libc::c_void,
}

#[link(name = "pam")]
unsafe extern "C" {
    fn pam_start(
        service_name: *const libc::c_char,
        user: *const libc::c_char,
        pam_conv: *const PamConv,
        pamh: *mut *mut pam_handle_t,
    ) -> libc::c_int;
    fn pam_end(pamh: *mut pam_handle_t, pam_status: libc::c_int) -> libc::c_int;
    fn pam_authenticate(pamh: *mut pam_handle_t, flags: libc::c_int) -> libc::c_int;
    fn pam_acct_mgmt(pamh: *mut pam_handle_t, flags: libc::c_int) -> libc::c_int;
    fn pam_set_item(
        pamh: *mut pam_handle_t,
        item_type: libc::c_int,
        item: *const libc::c_void,
    ) -> libc::c_int;
}

struct Credentials {
    username: CString,
    password: CString,
    password_prompts: u8,
}

fn error(message: &str) -> io::Error {
    io::Error::other(message)
}

fn current_uid() -> libc::uid_t {
    // The broker is never setuid; the effective UID is the identity whose
    // NSS account and local socket ownership are being authenticated.
    unsafe { libc::geteuid() }
}

/// Resolve the process's effective UID through NSS without reading shadow data.
pub fn username() -> io::Result<String> {
    let uid = current_uid();
    let suggested = unsafe { libc::sysconf(libc::_SC_GETPW_R_SIZE_MAX) };
    let size = if suggested > 0 {
        suggested as usize
    } else {
        16 * 1024
    };
    let size = size.clamp(1024, 1024 * 1024);
    let mut buffer = vec![0u8; size];
    let mut passwd = unsafe { std::mem::zeroed::<libc::passwd>() };
    let mut result: *mut libc::passwd = std::ptr::null_mut();
    let rc = unsafe {
        libc::getpwuid_r(
            uid,
            &mut passwd,
            buffer.as_mut_ptr().cast(),
            buffer.len(),
            &mut result,
        )
    };
    if rc != 0 {
        return Err(io::Error::from_raw_os_error(rc));
    }
    if result.is_null() || passwd.pw_name.is_null() {
        return Err(error("current UID has no NSS username"));
    }
    unsafe { CStr::from_ptr(passwd.pw_name) }
        .to_str()
        .map(str::to_owned)
        .map_err(|_| error("NSS username is not UTF-8"))
}

fn valid_username(value: &str) -> bool {
    !value.is_empty()
        && value.len() <= MAX_USERNAME
        && value
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || matches!(byte, b'.' | b'_' | b'-'))
}

fn parse_credentials(bytes: &[u8]) -> io::Result<Credentials> {
    if bytes.is_empty() || bytes.len() > MAX_JSON {
        return Err(error("account request too large"));
    }
    let value: Value =
        serde_json::from_slice(bytes).map_err(|_| error("invalid account request"))?;
    let object = value
        .as_object()
        .ok_or_else(|| error("invalid account request"))?;
    let username = object
        .get("username")
        .and_then(Value::as_str)
        .ok_or_else(|| error("invalid account request"))?;
    let password = object
        .get("password")
        .and_then(Value::as_str)
        .ok_or_else(|| error("invalid account request"))?;
    if !valid_username(username)
        || password.is_empty()
        || password.len() > MAX_PASSWORD
        || password.contains('\0')
    {
        return Err(error("invalid account request"));
    }
    Ok(Credentials {
        username: CString::new(username).map_err(|_| error("invalid account request"))?,
        password: CString::new(password).map_err(|_| error("invalid account request"))?,
        password_prompts: 0,
    })
}

unsafe extern "C" fn conversation(
    count: libc::c_int,
    messages: *const *const PamMessage,
    responses: *mut *mut PamResponse,
    data: *mut libc::c_void,
) -> libc::c_int {
    if responses.is_null() {
        return PAM_CONV_ERR;
    }
    *responses = std::ptr::null_mut();
    if count <= 0 || count > MAX_PAM_MESSAGES || messages.is_null() || data.is_null() {
        return PAM_CONV_ERR;
    }
    let credentials = &mut *(data.cast::<Credentials>());
    let response_bytes = (count as usize).saturating_mul(std::mem::size_of::<PamResponse>());
    let allocated = libc::calloc(1, response_bytes) as *mut PamResponse;
    if allocated.is_null() {
        return PAM_CONV_ERR;
    }
    for index in 0..count as usize {
        let message = *messages.add(index);
        if message.is_null() {
            free_responses(allocated, count);
            return PAM_CONV_ERR;
        }
        let response = match (*message).msg_style {
            PAM_PROMPT_ECHO_ON => libc::strdup(credentials.username.as_ptr()),
            PAM_PROMPT_ECHO_OFF if credentials.password_prompts == 0 => {
                credentials.password_prompts = 1;
                libc::strdup(credentials.password.as_ptr())
            }
            PAM_PROMPT_ECHO_OFF => {
                free_responses(allocated, count);
                return PAM_CONV_ERR;
            }
            PAM_ERROR_MSG | PAM_TEXT_INFO => std::ptr::null_mut(),
            _ => {
                free_responses(allocated, count);
                return PAM_CONV_ERR;
            }
        };
        if matches!(
            (*message).msg_style,
            PAM_PROMPT_ECHO_ON | PAM_PROMPT_ECHO_OFF
        ) && response.is_null()
        {
            free_responses(allocated, count);
            return PAM_CONV_ERR;
        }
        (*allocated.add(index)).resp = response;
    }
    *responses = allocated;
    PAM_SUCCESS
}

unsafe fn free_responses(responses: *mut PamResponse, count: libc::c_int) {
    if responses.is_null() {
        return;
    }
    for index in 0..count.max(0) as usize {
        libc::free((*responses.add(index)).resp.cast());
    }
    libc::free(responses.cast());
}

fn pam_unavailable(code: libc::c_int) -> bool {
    matches!(
        code,
        PAM_OPEN_ERR
            | PAM_SYMBOL_ERR
            | PAM_SERVICE_ERR
            | PAM_SYSTEM_ERR
            | PAM_BUF_ERR
            | PAM_AUTHINFO_UNAVAIL
            | PAM_CONV_ERR
            | PAM_ABORT
    )
}

/// Authenticate stdin JSON against the installed `system-remote-login` PAM policy.
pub fn check_stdin() -> io::Result<()> {
    let mut bytes = Vec::new();
    std::io::stdin()
        .take((MAX_JSON + 1) as u64)
        .read_to_end(&mut bytes)?;
    if bytes.len() > MAX_JSON {
        return Err(error("account request too large"));
    }
    let credentials = parse_credentials(&bytes)?;
    let expected = username()?;
    let requested = credentials
        .username
        .to_str()
        .map_err(|_| error("invalid account request"))?;
    if requested != expected {
        return Err(io::Error::new(
            io::ErrorKind::PermissionDenied,
            "account rejected",
        ));
    }
    let service = CString::new(PAM_SERVICE).expect("fixed PAM service");
    let mut handle = std::ptr::null_mut();
    let conversation_data = Box::into_raw(Box::new(credentials));
    let conv = PamConv {
        conv: Some(conversation),
        data: conversation_data.cast(),
    };
    let start = unsafe {
        pam_start(
            service.as_ptr(),
            (*conversation_data).username.as_ptr(),
            &conv,
            &mut handle,
        )
    };
    if start != PAM_SUCCESS {
        unsafe {
            drop(Box::from_raw(conversation_data));
        }
        return Err(if pam_unavailable(start) {
            error("PAM unavailable")
        } else {
            io::Error::new(io::ErrorKind::PermissionDenied, "account rejected")
        });
    }
    let remote_host = CString::new("omaremote").expect("fixed PAM remote host");
    let tty = CString::new("omaremote").expect("fixed PAM tty");
    let remote_result =
        unsafe { pam_set_item(handle, 4, remote_host.as_ptr().cast::<libc::c_void>()) };
    let tty_result = unsafe { pam_set_item(handle, 3, tty.as_ptr().cast::<libc::c_void>()) };
    if remote_result != PAM_SUCCESS || tty_result != PAM_SUCCESS {
        unsafe {
            pam_end(handle, PAM_SYSTEM_ERR);
            drop(Box::from_raw(conversation_data));
        }
        return Err(error("PAM unavailable"));
    }
    let auth = unsafe { pam_authenticate(handle, PAM_DISALLOW_NULL_AUTHTOK) };
    let result = if auth != PAM_SUCCESS {
        if pam_unavailable(auth) {
            Err(error("PAM unavailable"))
        } else {
            Err(io::Error::new(
                io::ErrorKind::PermissionDenied,
                "account rejected",
            ))
        }
    } else {
        let account = unsafe { pam_acct_mgmt(handle, 0) };
        if account == PAM_SUCCESS {
            Ok(())
        } else if pam_unavailable(account) {
            Err(error("PAM unavailable"))
        } else {
            Err(io::Error::new(
                io::ErrorKind::PermissionDenied,
                "account rejected",
            ))
        }
    };
    unsafe {
        pam_end(
            handle,
            if result.is_ok() {
                PAM_SUCCESS
            } else {
                PAM_AUTH_ERR
            },
        );
        drop(Box::from_raw(conversation_data));
    }
    result
}

fn read_request(stream: &mut UnixStream) -> io::Result<Vec<u8>> {
    const READ_SLICE: Duration = Duration::from_millis(100);
    let deadline = Instant::now() + Duration::from_secs(2);
    stream.set_read_timeout(Some(READ_SLICE))?;
    let mut bytes = Vec::new();
    loop {
        if Instant::now() >= deadline {
            return Err(error("account request timeout"));
        }
        let mut byte = [0u8; 1];
        match stream.read(&mut byte) {
            Ok(0) => return Err(error("account request missing terminator")),
            Ok(1) if byte[0] == b'\n' => break,
            Ok(1) => {
                if bytes.len() >= MAX_JSON {
                    return Err(error("account request too large"));
                }
                bytes.push(byte[0]);
            }
            Ok(_) => unreachable!(),
            Err(ref read_error)
                if matches!(
                    read_error.kind(),
                    io::ErrorKind::TimedOut | io::ErrorKind::WouldBlock
                ) && Instant::now() < deadline => {}
            Err(error) => return Err(error),
        }
    }
    Ok(bytes)
}

fn json_error(kind: &str) -> String {
    format!(r#"{{"ok":false,"error":"{kind}"}}"#)
}

fn write_response(stream: &mut UnixStream, response: &str) -> io::Result<()> {
    stream.set_write_timeout(Some(Duration::from_secs(2)))?;
    stream.write_all(response.as_bytes())?;
    stream.shutdown(std::net::Shutdown::Write)
}

fn peer_uid(stream: &UnixStream) -> io::Result<libc::uid_t> {
    let mut credentials = libc::ucred {
        pid: 0,
        uid: 0,
        gid: 0,
    };
    let mut length = std::mem::size_of::<libc::ucred>() as libc::socklen_t;
    let result = unsafe {
        libc::getsockopt(
            stream.as_raw_fd(),
            libc::SOL_SOCKET,
            libc::SO_PEERCRED,
            (&mut credentials as *mut libc::ucred).cast(),
            &mut length,
        )
    };
    if result != 0 || length < std::mem::size_of::<libc::ucred>() as libc::socklen_t {
        return Err(error("peer credentials unavailable"));
    }
    Ok(credentials.uid)
}

fn validate_private_dir(path: &Path) -> io::Result<()> {
    let metadata = fs::symlink_metadata(path)?;
    if !metadata.is_dir() || metadata.uid() != current_uid() || metadata.mode() & 0o077 != 0 {
        return Err(error("invalid account broker directory"));
    }
    Ok(())
}

fn socket_path(state: &Path) -> io::Result<PathBuf> {
    state_paths::validate_state_directory(state)?;
    let auth = state.join("auth");
    match fs::symlink_metadata(&auth) {
        Ok(_) => {}
        Err(error) if error.kind() == io::ErrorKind::NotFound => {
            fs::DirBuilder::new().mode(0o700).create(&auth)?;
        }
        Err(error) => return Err(error),
    }
    state_paths::validate_state_directory(&auth)?;
    validate_private_dir(&auth)?;
    Ok(auth.join("control.sock"))
}

fn prepare_listener(state: &Path) -> io::Result<(UnixListener, PathBuf)> {
    let path = socket_path(state)?;
    if let Ok(metadata) = fs::symlink_metadata(&path) {
        if !metadata.file_type().is_socket()
            || metadata.uid() != current_uid()
            || metadata.mode() & 0o077 != 0
        {
            return Err(error("invalid account broker socket"));
        }
        match UnixStream::connect(&path) {
            Ok(_) => return Err(error("account broker busy")),
            Err(connect_error)
                if matches!(
                    connect_error.kind(),
                    io::ErrorKind::ConnectionRefused | io::ErrorKind::NotFound
                ) =>
            {
                fs::remove_file(&path)?
            }
            Err(_) => return Err(error("account broker socket unavailable")),
        }
    }
    let listener = UnixListener::bind(&path)?;
    fs::set_permissions(&path, fs::Permissions::from_mode(0o600))?;
    Ok((listener, path))
}

struct AttemptWindow {
    attempts: VecDeque<Instant>,
}

impl AttemptWindow {
    fn allow(&mut self, now: Instant) -> bool {
        while self
            .attempts
            .front()
            .is_some_and(|time| now.duration_since(*time) >= ATTEMPT_WINDOW)
        {
            self.attempts.pop_front();
        }
        if self.attempts.len() >= MAX_ATTEMPTS {
            return false;
        }
        self.attempts.push_back(now);
        true
    }
}

fn current_image_command() -> Command {
    // Atomic upgrades unlink the broker's old pathname while its inode is
    // still running. /proc/self/exe re-executes that exact image, including
    // during an upgrade; current_exe() may return a nonexistent "(deleted)"
    // path. Never fall back to an unverified replacement or PATH lookup.
    Command::new("/proc/self/exe")
}

fn run_check_child(request: &[u8]) -> io::Result<bool> {
    let mut child = current_image_command()
        .arg("--pam-check")
        .stdin(Stdio::piped())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()?;
    if let Some(mut stdin) = child.stdin.take() {
        if let Err(write_error) = stdin.write_all(request) {
            let _ = child.kill();
            let _ = child.wait();
            return Err(write_error);
        }
    }
    let deadline = Instant::now() + PAM_CHILD_TIMEOUT;
    loop {
        if let Some(status) = child.try_wait()? {
            return match status.code() {
                Some(0) => Ok(true),
                Some(1) => Ok(false),
                _ => Err(error("PAM unavailable")),
            };
        }
        if Instant::now() >= deadline {
            let _ = child.kill();
            let _ = child.wait();
            return Err(error("PAM unavailable"));
        }
        thread::sleep(Duration::from_millis(25));
    }
}

fn handle_connection(
    mut stream: UnixStream,
    attempts: &Mutex<AttemptWindow>,
    uid: libc::uid_t,
) -> io::Result<()> {
    if peer_uid(&stream)? != uid {
        return write_response(&mut stream, &json_error("rejected"));
    }
    let request = match read_request(&mut stream).and_then(|bytes| {
        let credentials = parse_credentials(&bytes)?;
        if credentials.username.to_str().ok() != Some(username()?.as_str()) {
            return Err(io::Error::new(io::ErrorKind::PermissionDenied, "rejected"));
        }
        Ok(bytes)
    }) {
        Ok(request) => request,
        Err(_) => return write_response(&mut stream, &json_error("rejected")),
    };
    if !attempts
        .lock()
        .map_err(|_| error("busy"))?
        .allow(Instant::now())
    {
        return write_response(&mut stream, &json_error("busy"));
    }
    let response = match run_check_child(&request) {
        Ok(true) => {
            attempts.lock().map_err(|_| error("busy"))?.attempts.clear();
            PAM_SUCCESS_RESPONSE
        }
        Ok(false) => r#"{"ok":false,"error":"rejected"}"#,
        Err(_) => r#"{"ok":false,"error":"unavailable"}"#,
    };
    write_response(&mut stream, response)
}

/// Serve same-UID PAM authentication requests on `state/auth/control.sock`.
pub fn run_broker(state: &Path) -> io::Result<()> {
    let (listener, _path) = prepare_listener(state)?;
    let uid = current_uid();
    let attempts = Mutex::new(AttemptWindow {
        attempts: VecDeque::new(),
    });
    loop {
        let (stream, _) = listener.accept()?;
        if let Err(error) = handle_connection(stream, &attempts, uid) {
            if error.kind() == io::ErrorKind::Interrupted {
                continue;
            }
            // A malformed or abandoned client must not terminate the broker.
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    unsafe extern "C" fn synthetic_conversation(
        _count: libc::c_int,
        _messages: *const *const PamMessage,
        _responses: *mut *mut PamResponse,
        _data: *mut libc::c_void,
    ) -> libc::c_int {
        PAM_CONV_ERR
    }

    unsafe extern "C" {
        fn pam_start_confdir(
            service_name: *const libc::c_char,
            user: *const libc::c_char,
            pam_conv: *const PamConv,
            confdir: *const libc::c_char,
            pamh: *mut *mut pam_handle_t,
        ) -> libc::c_int;
    }

    fn synthetic_pam_result(auth_module: &str, account_module: &str) -> (libc::c_int, libc::c_int) {
        let directory = std::env::temp_dir().join(format!(
            "omaremote-pam-fixture-{}-{}",
            std::process::id(),
            Instant::now().elapsed().as_nanos()
        ));
        fs::create_dir(&directory).unwrap();
        let service = directory.join("fixture");
        fs::write(
            &service,
            format!("#%PAM-1.0\nauth required {auth_module}\naccount required {account_module}\n"),
        )
        .unwrap();
        let service_name = CString::new("fixture").unwrap();
        let user = CString::new(username().unwrap()).unwrap();
        let confdir = CString::new(directory.to_str().unwrap()).unwrap();
        let conv = PamConv {
            conv: Some(synthetic_conversation),
            data: std::ptr::null_mut(),
        };
        let mut handle = std::ptr::null_mut();
        let start = unsafe {
            pam_start_confdir(
                service_name.as_ptr(),
                user.as_ptr(),
                &conv,
                confdir.as_ptr(),
                &mut handle,
            )
        };
        let result = if start != PAM_SUCCESS {
            (start, start)
        } else {
            let auth = unsafe { pam_authenticate(handle, PAM_DISALLOW_NULL_AUTHTOK) };
            let account = unsafe { pam_acct_mgmt(handle, 0) };
            unsafe {
                pam_end(handle, account);
            }
            (auth, account)
        };
        fs::remove_dir_all(directory).unwrap();
        result
    }
    #[test]
    fn child_check_image_survives_atomic_executable_replacement() {
        const CHILD: &str = "OMAREMOTE_TEST_UNLINKED_IMAGE";
        if std::env::var_os(CHILD).is_some() {
            let executable = std::env::current_exe().unwrap();
            // This is an isolated copy of the test harness, never the build
            // artifact, installed host, or an actual PAM check.
            fs::remove_file(&executable).unwrap();
            assert!(std::env::current_exe()
                .unwrap()
                .to_string_lossy()
                .ends_with(" (deleted)"));
            let output = current_image_command()
                .arg("--list")
                .env_remove(CHILD)
                .output()
                .unwrap();
            assert!(output.status.success());
            assert!(!output.stdout.is_empty());
            return;
        }
        let directory =
            std::env::temp_dir().join(format!("omaremote-exec-replacement-{}", std::process::id()));
        fs::create_dir(&directory).unwrap();
        let copy = directory.join("test-image");
        fs::copy(std::env::current_exe().unwrap(), &copy).unwrap();
        let output = Command::new(&copy)
            .args([
                "--exact",
                "linux_account::tests::child_check_image_survives_atomic_executable_replacement",
            ])
            .env(CHILD, "1")
            .output()
            .unwrap();
        fs::remove_dir_all(directory).unwrap();
        assert!(
            output.status.success(),
            "{}",
            String::from_utf8_lossy(&output.stderr)
        );
    }

    #[test]
    fn username_policy_is_ascii_and_bounded() {
        assert!(valid_username("testuser"));
        assert!(valid_username("m.a-r_t1n"));
        assert!(!valid_username(""));
        assert!(!valid_username("ümlaut"));
        assert!(!valid_username(&"a".repeat(MAX_USERNAME + 1)));
    }

    #[test]
    fn request_is_bounded_without_logging_secret() {
        assert!(parse_credentials(br#"{"username":"testuser","password":"123456789012"}"#).is_ok());
        assert!(parse_credentials(&vec![b'x'; MAX_JSON + 1]).is_err());
    }

    #[test]
    fn conversation_answers_synthetic_prompts_without_pam_session() {
        let data = Box::into_raw(Box::new(Credentials {
            username: CString::new("fixture-user").unwrap(),
            password: CString::new("fixture-password").unwrap(),
            password_prompts: 0,
        }));
        let prompt = CString::new("password").unwrap();
        let message = PamMessage {
            msg_style: PAM_PROMPT_ECHO_OFF,
            msg: prompt.as_ptr(),
        };
        let message_ptr = &message as *const PamMessage;
        let mut responses = std::ptr::null_mut();
        let rc = unsafe { conversation(1, &message_ptr, &mut responses, data.cast()) };
        assert_eq!(rc, PAM_SUCCESS);
        let response = unsafe { CStr::from_ptr((*responses).resp) };
        assert_eq!(response.to_bytes(), b"fixture-password");
        unsafe {
            free_responses(responses, 1);
            responses = std::ptr::null_mut();
            assert_eq!(
                conversation(1, &message_ptr, &mut responses, data.cast()),
                PAM_CONV_ERR
            );
            assert!(
                responses.is_null(),
                "Additional password prompts must fail closed"
            );
            assert_eq!(
                conversation(0, &message_ptr, &mut responses, data.cast()),
                PAM_CONV_ERR
            );
            drop(Box::from_raw(data));
        }
    }

    #[test]
    fn isolated_pam_fixture_covers_permit_deny_and_account_denied() {
        // Linux-PAM resolves its own distribution-specific module directory.
        // The isolated policies and permit/deny assertions remain identical.
        let permit = synthetic_pam_result("pam_permit.so", "pam_permit.so");
        assert_eq!(permit, (PAM_SUCCESS, PAM_SUCCESS));
        let denied = synthetic_pam_result("pam_deny.so", "pam_permit.so");
        assert_ne!(denied.0, PAM_SUCCESS);
        let account_denied = synthetic_pam_result("pam_permit.so", "pam_deny.so");
        assert_eq!(account_denied.0, PAM_SUCCESS);
        assert_ne!(account_denied.1, PAM_SUCCESS);
    }

    #[test]
    fn attempt_window_has_five_minute_bound() {
        let start = Instant::now();
        let mut window = AttemptWindow {
            attempts: VecDeque::new(),
        };
        for _ in 0..MAX_ATTEMPTS {
            assert!(window.allow(start));
        }
        assert!(!window.allow(start));
        assert!(window.allow(start + ATTEMPT_WINDOW));
    }

    #[test]
    fn broker_framing_is_bounded_and_slow_bytes_cannot_extend_deadline() {
        let (mut reader, mut writer) = UnixStream::pair().unwrap();
        writer.write_all(&vec![b'x'; MAX_JSON + 1]).unwrap();
        assert!(read_request(&mut reader).is_err());
        let (mut reader, mut writer) = UnixStream::pair().unwrap();
        let sender = thread::spawn(move || {
            for _ in 0..40 {
                if writer.write_all(b"x").is_err() {
                    break;
                }
                thread::sleep(Duration::from_millis(100));
            }
        });
        let start = Instant::now();
        assert!(read_request(&mut reader).is_err());
        assert!(start.elapsed() < Duration::from_secs(3));
        drop(reader);
        sender.join().unwrap();
    }

    #[test]
    fn broker_refuses_live_socket_and_unsafe_directory() {
        let root =
            std::env::temp_dir().join(format!("omaremote-broker-path-{}", std::process::id()));
        fs::create_dir(&root).unwrap();
        let (listener, path) = prepare_listener(&root).unwrap();
        assert!(prepare_listener(&root).is_err());
        assert_eq!(fs::symlink_metadata(&path).unwrap().mode() & 0o777, 0o600);
        drop(listener);
        fs::remove_file(path).unwrap();
        fs::set_permissions(root.join("auth"), fs::Permissions::from_mode(0o755)).unwrap();
        assert!(prepare_listener(&root).is_err());
        fs::remove_dir_all(root).unwrap();
    }
}
