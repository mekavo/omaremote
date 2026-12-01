//! Local owner controls, deliberately separate from the remote desktop API.
use crate::{devices, state_paths, PairingState, PAIRING_ATTEMPTS};
use serde_json::{json, Value};
use std::fs;
use std::io::{self, Read, Write};
use std::os::fd::AsRawFd;
use std::os::unix::fs::{DirBuilderExt, FileTypeExt, MetadataExt, OpenOptionsExt, PermissionsExt};
use std::os::unix::net::{UnixListener, UnixStream};
use std::os::unix::process::CommandExt;
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::{
    atomic::{AtomicBool, Ordering},
    Arc, Mutex,
};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

const REQUEST_LIMIT: usize = 4096;
const RESPONSE_LIMIT: usize = 1024 * 1024;
const DEADLINE: Duration = Duration::from_secs(2);
// Retain the diagnostic client budget for older hosts; current probes share a
// combined poll deadline of one second so they do not starve two-second controls.
const DIAGNOSTIC_REPLY_DEADLINE: Duration = Duration::from_secs(6);

fn executable_available(name: &str) -> bool {
    std::env::var_os("PATH")
        .into_iter()
        .flat_map(|path| std::env::split_paths(&path).collect::<Vec<_>>())
        .map(|directory| directory.join(name))
        .any(|path| {
            fs::metadata(path)
                .map(|metadata| {
                    metadata.is_file() && {
                        use std::os::unix::fs::PermissionsExt;
                        metadata.permissions().mode() & 0o111 != 0
                    }
                })
                .unwrap_or(false)
        })
}

fn bounded_version_command(command: &str, args: &[&str]) -> Option<String> {
    // Own a process group and poll a nonblocking pipe: a successful wrapper
    // exit is not proof that descendants have closed stdout.
    struct Probe(Child);
    impl Drop for Probe {
        fn drop(&mut self) {
            unsafe {
                libc::kill(-(self.0.id() as libc::pid_t), libc::SIGKILL);
            }
            let _ = self.0.wait();
        }
    }
    let mut probe = Probe(
        Command::new(command)
            .args(args)
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::null())
            .process_group(0)
            .spawn()
            .ok()?,
    );
    let mut pipe = probe.0.stdout.take()?;
    let fd = pipe.as_raw_fd();
    unsafe {
        let flags = libc::fcntl(fd, libc::F_GETFL);
        if flags < 0 || libc::fcntl(fd, libc::F_SETFL, flags | libc::O_NONBLOCK) < 0 {
            return None;
        }
    }
    let deadline = Instant::now() + Duration::from_millis(500);
    let mut bytes = Vec::new();
    let mut eof = false;
    loop {
        let mut buffer = [0; 512];
        loop {
            match pipe.read(&mut buffer) {
                Ok(0) => {
                    eof = true;
                    break;
                }
                Ok(count) => {
                    bytes.extend_from_slice(&buffer[..count]);
                    if bytes.len() > 4096 {
                        return None;
                    }
                }
                Err(error) if error.kind() == io::ErrorKind::WouldBlock => break,
                Err(_) => return None,
            }
        }
        if let Some(status) = probe.0.try_wait().ok()? {
            if !status.success() {
                return None;
            }
            if eof {
                break;
            }
        }
        if Instant::now() >= deadline {
            return None;
        }
        thread::sleep(Duration::from_millis(5));
    }
    let output = String::from_utf8(bytes).ok()?;
    let line = output.lines().next()?.trim();
    (!line.is_empty() && line.len() <= 256 && !line.chars().any(char::is_control))
        .then(|| line.to_owned())
}

fn omarchy_version() -> Option<String> {
    let root = std::env::var_os("OMARCHY_PATH")
        .map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from("/usr/share/omarchy"));
    read_omarchy_version(&root.join("version"))
}

fn read_omarchy_version(path: &Path) -> Option<String> {
    let file = fs::OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NONBLOCK | libc::O_NOCTTY)
        .open(path)
        .ok()?;
    if !file.metadata().ok()?.is_file() {
        return None;
    }
    let mut data = String::new();
    file.take(1025).read_to_string(&mut data).ok()?;
    if data.len() > 1024 {
        return None;
    }
    let line = data.lines().next()?.trim();
    (!line.is_empty() && line.len() <= 128 && !line.chars().any(char::is_control))
        .then(|| line.to_owned())
}

fn private_directory(state: &Path, create: bool) -> io::Result<PathBuf> {
    state_paths::validate_state_directory(state)?;
    let directory = state.join("owner");
    if create {
        match fs::DirBuilder::new().mode(0o700).create(&directory) {
            Ok(()) => (),
            Err(error) if error.kind() == io::ErrorKind::AlreadyExists => (),
            Err(error) => return Err(error),
        }
    }
    state_paths::validate_state_directory(&directory)?;
    let metadata = fs::symlink_metadata(&directory)?;
    if metadata.mode() & 0o777 != 0o700 {
        return Err(io::Error::other("owner directory must have mode 0700"));
    }
    Ok(directory)
}

fn socket_metadata(path: &Path) -> io::Result<fs::Metadata> {
    let metadata = fs::symlink_metadata(path)?;
    if !metadata.file_type().is_socket()
        || metadata.uid() != state_paths::current_uid()?
        || metadata.mode() & 0o777 != 0o600
    {
        return Err(io::Error::other("invalid owner socket"));
    }
    Ok(metadata)
}

fn remaining(deadline: Instant) -> io::Result<Duration> {
    deadline
        .checked_duration_since(Instant::now())
        .filter(|duration| !duration.is_zero())
        .ok_or_else(|| io::Error::new(io::ErrorKind::TimedOut, "owner request timed out"))
}

fn read_message(stream: &mut UnixStream, limit: usize) -> io::Result<Value> {
    read_message_with_budget(stream, limit, DEADLINE)
}

fn read_message_with_budget(
    stream: &mut UnixStream,
    limit: usize,
    budget: Duration,
) -> io::Result<Value> {
    let deadline = Instant::now() + budget;
    let mut message = Vec::new();
    let mut buffer = [0; 4096];
    loop {
        stream.set_read_timeout(Some(remaining(deadline)?))?;
        let count = stream.read(&mut buffer)?;
        if count == 0 {
            return Err(io::Error::other("incomplete owner message"));
        }
        if message.len() + count > limit {
            return Err(io::Error::other("owner message too large"));
        }
        message.extend_from_slice(&buffer[..count]);
        if let Some(end) = message.iter().position(|byte| *byte == b'\n') {
            if end + 1 != message.len() {
                return Err(io::Error::other("trailing owner message"));
            }
            return serde_json::from_slice(&message[..end])
                .map_err(|_| io::Error::other("invalid owner message"));
        }
    }
}

fn write_message(stream: &mut UnixStream, value: &Value) -> io::Result<()> {
    let mut bytes = serde_json::to_vec(value).map_err(io::Error::other)?;
    bytes.push(b'\n');
    if bytes.len() > RESPONSE_LIMIT {
        return Err(io::Error::other("owner response too large"));
    }
    let deadline = Instant::now() + DEADLINE;
    let mut offset = 0;
    while offset < bytes.len() {
        stream.set_write_timeout(Some(remaining(deadline)?))?;
        let count = stream.write(&bytes[offset..])?;
        if count == 0 {
            return Err(io::Error::new(
                io::ErrorKind::WriteZero,
                "owner response interrupted",
            ));
        }
        offset += count;
    }
    Ok(())
}

fn same_user_peer(stream: &UnixStream) -> io::Result<()> {
    let mut credential: libc::ucred = unsafe { std::mem::zeroed() };
    let mut size = std::mem::size_of::<libc::ucred>() as libc::socklen_t;
    let result = unsafe {
        libc::getsockopt(
            stream.as_raw_fd(),
            libc::SOL_SOCKET,
            libc::SO_PEERCRED,
            (&mut credential as *mut libc::ucred).cast(),
            &mut size,
        )
    };
    if result != 0
        || size as usize != std::mem::size_of::<libc::ucred>()
        || credential.uid != state_paths::current_uid()?
        || credential.pid <= 0
    {
        return Err(io::Error::new(
            io::ErrorKind::PermissionDenied,
            "owner peer mismatch",
        ));
    }
    Ok(())
}

fn monotonic_ms() -> io::Result<u64> {
    let mut time = libc::timespec {
        tv_sec: 0,
        tv_nsec: 0,
    };
    if unsafe { libc::clock_gettime(libc::CLOCK_MONOTONIC, &mut time) } != 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(time.tv_sec as u64 * 1000 + time.tv_nsec as u64 / 1_000_000)
}

fn check_request_deadline(deadline: Option<&Value>) -> io::Result<()> {
    if let Some(value) = deadline {
        let expires = value
            .as_u64()
            .ok_or_else(|| io::Error::other("invalid owner deadline"))?;
        if monotonic_ms()? >= expires {
            return Err(io::Error::new(
                io::ErrorKind::TimedOut,
                "owner request expired",
            ));
        }
    }
    Ok(())
}

fn answer(
    request: Value,
    pairing: &Mutex<PairingState>,
    fingerprint: Option<&str>,
    registry: &Mutex<devices::Registry>,
    account_path: &Path,
    activity: &Mutex<crate::session::Session>,
    instance: &str,
) -> io::Result<Value> {
    let object = request
        .as_object()
        .ok_or_else(|| io::Error::other("invalid owner request"))?;
    let op = object
        .get("op")
        .and_then(Value::as_str)
        .ok_or_else(|| io::Error::other("missing operation"))?;
    if object.keys().any(|key| {
        key != "op"
            && key != "deadline_ms"
            && !(op == "revoke" && key == "device_id")
            && !(matches!(op, "take-control" | "retry-recovery")
                && (key == "generation" || key == "instance"))
    }) {
        return Err(io::Error::other("unknown request field"));
    }
    let deadline = object.get("deadline_ms");
    check_request_deadline(deadline)?;
    match op {
        // Immutable public server identity must remain available while a
        // display worker is called under the session mutex. Requiring full
        // session status here would make the cosmetic cover depend on itself.
        "host-instance" => Ok(json!({"ok":true,"instance":instance})),
        "session-status" => {
            // Dependency/version probes are read-only but may invoke bounded
            // helper processes; perform them before taking the activity lock.
            let executable = std::env::current_exe().ok();
            let recorder_available = executable
                .as_ref()
                .map(|path| path.with_file_name("wf-recorder").is_file())
                .unwrap_or(false)
                || executable_available("wf-recorder");
            let media_helper_available = executable
                .as_ref()
                .map(|path| path.with_file_name("omaremote-media.py").is_file())
                .unwrap_or(false);
            let gstreamer_available = if media_helper_available {
                bounded_version_command(
                    "/usr/bin/python3",
                    &["-I", "-c", "import gi; gi.require_version('Gst', '1.0'); gi.require_version('GstWebRTC', '1.0'); print('ok')"],
                )
                .is_some()
            } else {
                false
            };
            let hyprland_version = bounded_version_command("hyprctl", &["version"]);
            let omarchy_version_value = omarchy_version();
            let secure_reconnect_configured =
                crate::desktop_unlock::available(account_path.parent().unwrap());
            let state = activity
                .try_lock()
                .map_err(|_| io::Error::other("session busy"))?;
            let device_name = match state.controller() {
                Some(token) => registry
                    .lock()
                    .map_err(|_| io::Error::other("registry unavailable"))?
                    .name_for_token(token)?,
                None => None,
            };
            let (stage, reason_code, updated_at) = state.diagnostic();
            let (stage, reason_code) = if state.needs_lock() && reason_code == "ready" {
                ("recovery", "previous_session_recovery")
            } else {
                (stage, reason_code)
            };
            Ok(json!({"ok":true,"active":state.controller().is_some(),
                "generation":state.generation(),"generation_text":state.generation().to_string(),"recovering":state.needs_lock(),
                "device_name":device_name,"managed":state.display_resource.is_some(),
                "host_pid":std::process::id(),"instance":instance,"lock_on_exit":state.lock_on_disconnect(),
                "stage":stage,"reason_code":reason_code,"updated_at":updated_at,
                "host_version":env!("CARGO_PKG_VERSION"),"omarchy_version":omarchy_version_value,
                "hyprland_version":hyprland_version,
                "recorder_available":recorder_available,"media_helper_available":media_helper_available,
                "gstreamer_available":gstreamer_available,"ydotool_available":executable_available("ydotool"),
                "secure_reconnect_configured":secure_reconnect_configured,
                "capture_constraint":"one_unrotated_output"}))
        }
        "take-control" => {
            if object.get("instance").and_then(Value::as_str) != Some(instance) {
                return Err(io::Error::new(
                    io::ErrorKind::PermissionDenied,
                    "host instance changed",
                ));
            }
            let generation = object
                .get("generation")
                .and_then(Value::as_u64)
                .filter(|value| *value > 0)
                .ok_or_else(|| io::Error::other("invalid session generation"))?;
            let mut state = activity
                .try_lock()
                .map_err(|_| io::Error::other("session busy"))?;
            check_request_deadline(deadline)?;
            state.take_back_control(generation)?;
            Ok(json!({"ok":true,"recovering":true,"lock_on_exit":state.lock_on_disconnect()}))
        }
        "retry-recovery" => {
            if object.get("instance").and_then(Value::as_str) != Some(instance) {
                return Err(io::Error::new(
                    io::ErrorKind::PermissionDenied,
                    "host instance changed",
                ));
            }
            let generation = object
                .get("generation")
                .and_then(Value::as_u64)
                .filter(|value| *value > 0)
                .ok_or_else(|| io::Error::other("invalid session generation"))?;
            let mut state = activity
                .try_lock()
                .map_err(|_| io::Error::other("session busy"))?;
            check_request_deadline(deadline)?;
            state.request_lock_retry(generation)?;
            Ok(json!({"ok":true,"scheduled":true,"generation":generation,"instance":instance}))
        }
        "account-status" => crate::account::status(account_path),
        "status" | "pair" | "close-pairing" => {
            let mut state = pairing
                .try_lock()
                .map_err(|_| io::Error::other("pairing unavailable"))?;
            if op == "pair" {
                let code = (0..8)
                    .map(|_| crate::pairing_code())
                    .find_map(|result| match result {
                        Ok(code) if code != state.code => Some(Ok(code)),
                        Ok(_) => None,
                        Err(error) => Some(Err(error)),
                    })
                    .unwrap_or_else(|| Err(io::Error::other("could not rotate pairing code")))?;
                check_request_deadline(deadline)?;
                *state = PairingState {
                    code,
                    expires: Instant::now() + Duration::from_secs(300),
                    used: false,
                    attempts_left: PAIRING_ATTEMPTS,
                };
                return Ok(
                    json!({"ok":true,"code":state.code,"expires_in":300,"fingerprint":fingerprint,"instance":instance}),
                );
            }
            if op == "close-pairing" {
                check_request_deadline(deadline)?;
                state.used = true;
                return Ok(json!({"ok":true}));
            }
            let seconds = state
                .expires
                .saturating_duration_since(Instant::now())
                .as_secs();
            Ok(
                json!({"ok":true,"fingerprint":fingerprint,"instance":instance,"pairing_seconds":seconds,
                "pairing_available":!state.used && state.attempts_left > 0 && seconds > 0,
                "desktop_unlock_configured": account_path.parent().is_some_and(crate::desktop_unlock::available)}),
            )
        }
        "devices" => {
            let records = registry
                .lock()
                .map_err(|_| io::Error::other("registry unavailable"))?
                .list()?;
            Ok(
                json!({"ok":true,"devices":records.into_iter().map(|(id,name)|json!({"id":id,"name":name})).collect::<Vec<_>>()}),
            )
        }
        "revoke" => {
            let id = object
                .get("device_id")
                .and_then(Value::as_str)
                .filter(|id| id.len() == 48 && id.bytes().all(|byte| byte.is_ascii_hexdigit()))
                .ok_or_else(|| io::Error::other("invalid device ID"))?;
            let registry = registry
                .try_lock()
                .map_err(|_| io::Error::other("registry unavailable"))?;
            check_request_deadline(deadline)?;
            registry.revoke(id)?;
            Ok(json!({"ok":true}))
        }
        _ => Err(io::Error::other("unknown owner operation")),
    }
}

pub struct Server {
    path: PathBuf,
    inode: u64,
    stop: Arc<AtomicBool>,
    thread: Option<JoinHandle<()>>,
}
impl Drop for Server {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Relaxed);
        if let Some(thread) = self.thread.take() {
            let _ = thread.join();
        }
        if fs::symlink_metadata(&self.path).is_ok_and(|metadata| {
            metadata.file_type().is_socket()
                && metadata.ino() == self.inode
                && Some(metadata.uid()) == state_paths::current_uid().ok()
        }) {
            let _ = fs::remove_file(&self.path);
        }
    }
}

/// Caller must hold the host's exclusive state lock before removing stale sockets.
pub fn start(
    state: &Path,
    pairing: Arc<Mutex<PairingState>>,
    fingerprint: Option<String>,
    registry: Arc<Mutex<devices::Registry>>,
    activity: Arc<Mutex<crate::session::Session>>,
) -> io::Result<Server> {
    // Generation counters restart with the host. Bind takeover to this owner
    // server's lifetime too, so a stale overlay cannot target a replacement.
    let mut entropy = [0; 16];
    fs::File::open("/dev/urandom")?.read_exact(&mut entropy)?;
    let instance: String = entropy.iter().map(|byte| format!("{byte:02x}")).collect();
    let path = private_directory(state, true)?.join("control.sock");
    match socket_metadata(&path) {
        Ok(_) => fs::remove_file(&path)?,
        Err(error) if error.kind() == io::ErrorKind::NotFound => (),
        Err(error) => return Err(error),
    }
    let listener = UnixListener::bind(&path)?;
    let mut server = Server {
        inode: fs::symlink_metadata(&path)?.ino(),
        path,
        stop: Arc::new(AtomicBool::new(false)),
        thread: None,
    };
    fs::set_permissions(&server.path, fs::Permissions::from_mode(0o600))?;
    listener.set_nonblocking(true)?;
    let stop = Arc::clone(&server.stop);
    let account_path = state.join("account.json");
    server.thread = Some(thread::Builder::new().name("omaremote-owner".into()).spawn(move || {
        while !stop.load(Ordering::Relaxed) {
            match listener.accept() {
                Ok((mut stream, _)) => {
                    let result = same_user_peer(&stream).and_then(|()| read_message(&mut stream, REQUEST_LIMIT))
                        .and_then(|request| answer(request, &pairing, fingerprint.as_deref(), &registry, &account_path, &activity, &instance));
                    let response = result.unwrap_or_else(|_| json!({"ok":false,"error":"Owner request failed. Check the operation and host state."}));
                    let _ = write_message(&mut stream, &response);
                }
                Err(error) if error.kind() == io::ErrorKind::WouldBlock => thread::sleep(Duration::from_millis(25)),
                Err(_) => break,
            }
        }
    })?);
    Ok(server)
}

#[cfg(test)]
pub fn request(state: &Path, operation: &str, device_id: Option<&str>) -> io::Result<Value> {
    request_with_generation(state, operation, device_id, None, None)
}

pub fn request_with_generation(
    state: &Path,
    operation: &str,
    device_id: Option<&str>,
    generation: Option<u64>,
    instance: Option<&str>,
) -> io::Result<Value> {
    if (generation.is_some() || instance.is_some())
        && !matches!(operation, "take-control" | "retry-recovery")
    {
        return Err(io::Error::other("unexpected session generation"));
    }
    let path = private_directory(state, false)?.join("control.sock");
    socket_metadata(&path)?;
    let mut stream = crate::connections::connect_local(&path)?;
    same_user_peer(&stream)?;
    let mut message = json!({"op":operation});
    if matches!(
        operation,
        "pair" | "close-pairing" | "revoke" | "take-control" | "retry-recovery"
    ) {
        message["deadline_ms"] = json!(monotonic_ms()? + DEADLINE.as_millis() as u64);
    }
    if let Some(id) = device_id {
        message["device_id"] = json!(id);
    }
    if let Some(value) = generation {
        message["generation"] = json!(value);
    }
    if let Some(value) = instance {
        message["instance"] = json!(value);
    }
    write_message(&mut stream, &message)?;
    let budget = if operation == "session-status" {
        DIAGNOSTIC_REPLY_DEADLINE
    } else {
        DEADLINE
    };
    let response = read_message_with_budget(&mut stream, RESPONSE_LIMIT, budget)?;
    if response["ok"].as_bool() != Some(true) {
        return Err(io::Error::other("owner request rejected"));
    }
    Ok(response)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::Shutdown;
    use std::os::unix::fs::symlink;

    #[test]
    fn expired_owner_mutation_does_not_rotate_pairing_code() {
        let pairing = Mutex::new(PairingState {
            code: "123456".into(),
            expires: Instant::now() + DEADLINE,
            used: false,
            attempts_left: PAIRING_ATTEMPTS,
        });
        let registry = Mutex::new(devices::Registry::new(Path::new("unused-registry").into()));
        let activity = Mutex::new(crate::session::Session::default());
        let result = answer(
            json!({"op":"pair","deadline_ms":monotonic_ms().unwrap()}),
            &pairing,
            None,
            &registry,
            Path::new("unused-account"),
            &activity,
            "fixture",
        );
        assert_eq!(result.unwrap_err().kind(), io::ErrorKind::TimedOut);
        assert_eq!(pairing.lock().unwrap().code, "123456");
    }

    struct Fixture {
        directory: PathBuf,
    }
    impl Fixture {
        fn new() -> Self {
            let directory = std::env::temp_dir().join(format!(
                "omaremote-owner-{}-{}",
                std::process::id(),
                std::time::SystemTime::now()
                    .duration_since(std::time::UNIX_EPOCH)
                    .unwrap()
                    .as_nanos()
            ));
            fs::create_dir(&directory).unwrap();
            Self { directory }
        }
    }
    impl Drop for Fixture {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.directory);
        }
    }
    fn state() -> Arc<Mutex<PairingState>> {
        Arc::new(Mutex::new(PairingState {
            code: "000001".into(),
            expires: Instant::now() + Duration::from_secs(300),
            used: false,
            attempts_left: PAIRING_ATTEMPTS,
        }))
    }

    #[test]
    fn omarchy_version_ignores_pipes_and_overlong_files() {
        let fixture = Fixture::new();
        let path = fixture.directory.join("version");
        assert!(Command::new("mkfifo")
            .arg(&path)
            .status()
            .unwrap()
            .success());
        assert_eq!(read_omarchy_version(&path), None);
        fs::remove_file(&path).unwrap();

        fs::write(&path, "4.5.0\n").unwrap();
        assert_eq!(read_omarchy_version(&path).as_deref(), Some("4.5.0"));
        fs::write(&path, format!("4.5.0\n{}", "x".repeat(1024))).unwrap();
        assert_eq!(read_omarchy_version(&path), None);
    }

    #[test]
    fn sequential_diagnostic_probes_fit_the_control_deadline() {
        let started = Instant::now();
        for _ in 0..2 {
            assert!(bounded_version_command("/bin/sh", &["-c", "trap '' TERM; sleep 5"]).is_none());
        }
        assert!(
            started.elapsed() < DEADLINE,
            "probes starved owner controls: {:?}",
            started.elapsed()
        );
    }

    #[test]
    fn diagnostic_deadline_includes_descendant_pipe_collection() {
        let started = Instant::now();
        assert!(bounded_version_command(
            "/bin/sh",
            &["-c", "(trap '' TERM; sleep 5) & echo version"]
        )
        .is_none());
        assert!(
            started.elapsed() < Duration::from_secs(1),
            "descendant pipe exceeded deadline: {:?}",
            started.elapsed()
        );
        assert_eq!(
            bounded_version_command("/bin/sh", &["-c", "printf 'fixture-version\\n'"]),
            Some("fixture-version".into())
        );
    }

    #[test]
    fn diagnostic_reply_budget_does_not_extend_control_requests() {
        for (operation, expected_success) in [("session-status", true), ("status", false)] {
            let fixture = Fixture::new();
            let socket = private_directory(&fixture.directory, true)
                .unwrap()
                .join("control.sock");
            let listener = UnixListener::bind(&socket).unwrap();
            fs::set_permissions(&socket, fs::Permissions::from_mode(0o600)).unwrap();
            let worker = thread::spawn(move || {
                let (mut stream, _) = listener.accept().unwrap();
                read_message(&mut stream, REQUEST_LIMIT).unwrap();
                // Preserve diagnostic-client compatibility with older hosts;
                // current host probes have a shorter combined budget.
                thread::sleep(Duration::from_secs(3));
                let _ = write_message(&mut stream, &json!({"ok":true}));
            });
            let result = request(&fixture.directory, operation, None);
            worker.join().unwrap();
            assert_eq!(result.is_ok(), expected_success, "{operation}: {result:?}");
        }
    }

    #[test]
    fn local_owner_rotates_closes_and_revokes_without_remote_session_operations() {
        let fixture = Fixture::new();
        let _lock = crate::lock_recovery::acquire(&fixture.directory).unwrap();
        let pairing = state();
        let registry = Arc::new(Mutex::new(devices::Registry::new(
            fixture.directory.join("devices.json"),
        )));
        let (id, token) = registry.lock().unwrap().issue("Test phone").unwrap();
        let server = start(
            &fixture.directory,
            Arc::clone(&pairing),
            Some("ab".repeat(32)),
            Arc::clone(&registry),
            Arc::new(Mutex::new(crate::session::Session::default())),
        )
        .unwrap();
        let status = request(&fixture.directory, "status", None).unwrap();
        assert_eq!(status["fingerprint"], "ab".repeat(32));
        assert!(status.get("code").is_none());
        let response = request(&fixture.directory, "pair", None).unwrap();
        let identity = request(&fixture.directory, "host-instance", None).unwrap();
        assert_eq!(status["instance"], identity["instance"]);
        assert_eq!(response["instance"], identity["instance"]);
        let code = response["code"].as_str().unwrap();
        assert_eq!(code.len(), 6);
        assert!(code.bytes().all(|byte| byte.is_ascii_digit()));
        assert_ne!(code, "000001");
        assert!(crate::register_device(r#"{"code":"000001"}"#, "synthetic", &pairing).is_err());
        assert!(
            crate::register_device(&json!({"code":code}).to_string(), "synthetic", &pairing)
                .is_ok()
        );
        assert_eq!(
            request(&fixture.directory, "status", None).unwrap()["pairing_available"],
            false
        );
        let second = request(&fixture.directory, "pair", None).unwrap();
        request(&fixture.directory, "close-pairing", None).unwrap();
        assert!(crate::register_device(
            &json!({"code":second["code"]}).to_string(),
            "synthetic",
            &pairing
        )
        .is_err());
        let list = request(&fixture.directory, "devices", None).unwrap();
        assert_eq!(list["devices"][0], json!({"id":id,"name":"Test phone"}));
        assert!(!list.to_string().contains(&token));
        assert!(!list.to_string().contains("token_hash"));
        request(&fixture.directory, "revoke", Some(&id)).unwrap();
        assert!(!registry.lock().unwrap().authorized(&token));
        assert!(request(&fixture.directory, "revoke", Some("../devices.json")).is_err());
        assert!(request(&fixture.directory, "unknown", None).is_err());
        assert_eq!(
            fs::metadata(fixture.directory.join("owner"))
                .unwrap()
                .mode()
                & 0o777,
            0o700
        );
        assert_eq!(
            socket_metadata(&fixture.directory.join("owner/control.sock"))
                .unwrap()
                .mode()
                & 0o777,
            0o600
        );
        drop(server);
        assert!(!fixture.directory.join("owner/control.sock").exists());
    }

    #[test]
    fn host_identity_is_available_while_display_setup_holds_session_lock() {
        let fixture = Fixture::new();
        let _lock = crate::lock_recovery::acquire(&fixture.directory).unwrap();
        let registry = Arc::new(Mutex::new(devices::Registry::new(
            fixture.directory.join("devices.json"),
        )));
        let activity = Arc::new(Mutex::new(crate::session::Session::default()));
        let _server = start(
            &fixture.directory,
            state(),
            None,
            registry,
            Arc::clone(&activity),
        )
        .unwrap();
        let expected =
            request(&fixture.directory, "session-status", None).unwrap()["instance"].clone();
        let _busy = activity.lock().unwrap();
        assert!(request(&fixture.directory, "session-status", None).is_err());
        let identity = request(&fixture.directory, "host-instance", None).unwrap();
        assert_eq!(identity, json!({"ok":true,"instance":expected}));
    }

    #[test]
    fn session_status_and_takeover_are_local_generation_fenced_and_secret_free() {
        let fixture = Fixture::new();
        let _lock = crate::lock_recovery::acquire(&fixture.directory).unwrap();
        let registry = Arc::new(Mutex::new(devices::Registry::new(
            fixture.directory.join("devices.json"),
        )));
        let (_, token) = registry.lock().unwrap().issue("Synthetic phone").unwrap();
        let activity = Arc::new(Mutex::new(crate::session::Session::default()));
        let _server = start(
            &fixture.directory,
            state(),
            None,
            Arc::clone(&registry),
            Arc::clone(&activity),
        )
        .unwrap();
        let idle = request(&fixture.directory, "session-status", None).unwrap();
        assert_eq!(idle["active"], false);
        assert_eq!(idle["recovering"], false);
        assert!(idle["host_version"].as_str().is_some());
        assert_eq!(idle["capture_constraint"], "one_unrotated_output");
        for key in [
            "recorder_available",
            "media_helper_available",
            "gstreamer_available",
            "ydotool_available",
            "secure_reconnect_configured",
        ] {
            assert!(idle[key].is_boolean(), "missing readiness field: {key}");
        }
        assert!(
            request_with_generation(&fixture.directory, "take-control", None, Some(1), None)
                .is_err()
        );
        let lease = "c".repeat(48);
        activity
            .lock()
            .unwrap()
            .start_with_policy(Instant::now(), &token, &lease, false)
            .unwrap();
        let status = request(&fixture.directory, "session-status", None).unwrap();
        let first = status["generation"].as_u64().unwrap();
        let instance = status["instance"].as_str().unwrap();
        assert_eq!(status["active"], true);
        assert_eq!(status["managed"], false);
        assert_eq!(status["device_name"], "Synthetic phone");
        assert!(!status.to_string().contains(&token));
        assert!(!status.to_string().contains(&lease));
        assert!(!status.to_string().contains("token_hash"));
        activity
            .lock()
            .unwrap()
            .start_with_policy(Instant::now(), &token, "new-lease", false)
            .unwrap();
        assert!(request_with_generation(
            &fixture.directory,
            "take-control",
            None,
            Some(first),
            Some(instance)
        )
        .is_err());
        assert!(activity.lock().unwrap().owned_by(&token, "new-lease"));
        assert!(request_with_generation(
            &fixture.directory,
            "take-control",
            Some("unexpected"),
            Some(first + 1),
            Some(instance)
        )
        .is_err());
        assert!(request(&fixture.directory, "take-control", None).is_err());
        let generation = request(&fixture.directory, "session-status", None).unwrap()["generation"]
            .as_u64()
            .unwrap();
        assert!(request_with_generation(
            &fixture.directory,
            "take-control",
            None,
            Some(generation),
            Some("wrong-host-instance")
        )
        .is_err());
        assert!(activity.lock().unwrap().owned_by(&token, "new-lease"));
        let response = request_with_generation(
            &fixture.directory,
            "take-control",
            None,
            Some(generation),
            Some(instance),
        )
        .unwrap();
        assert_eq!(response["recovering"], true);
        assert_eq!(response["lock_on_exit"], false);
        let status = request(&fixture.directory, "session-status", None).unwrap();
        assert_eq!(status["active"], false);
        assert_eq!(status["managed"], false);
        assert_eq!(status["recovering"], true);
        assert!(status["device_name"].is_null());
        assert!(!activity.lock().unwrap().owned_by(&token, "new-lease"));
        assert!(!activity.lock().unwrap().can_resume(&token, "new-lease"));
        assert!(activity.lock().unwrap().needs_lock());
        let recovery_generation = status["generation"].as_u64().unwrap();
        assert!(request_with_generation(
            &fixture.directory,
            "retry-recovery",
            None,
            Some(recovery_generation),
            Some(instance)
        )
        .is_ok());
        assert!(request_with_generation(
            &fixture.directory,
            "retry-recovery",
            None,
            Some(recovery_generation),
            Some("wrong-host-instance")
        )
        .is_err());
        assert!(request_with_generation(
            &fixture.directory,
            "retry-recovery",
            None,
            Some(recovery_generation + 1),
            Some(instance)
        )
        .is_err());
        activity.lock().unwrap().display_operation =
            Some((recovery_generation, "owner".into(), "lease".into()));
        assert!(request_with_generation(
            &fixture.directory,
            "retry-recovery",
            None,
            Some(recovery_generation),
            Some(instance)
        )
        .is_err());
        activity.lock().unwrap().display_operation = None;
        assert!(!activity.lock().unwrap().lock_on_disconnect());
        assert!(request_with_generation(
            &fixture.directory,
            "take-control",
            None,
            Some(generation),
            Some(instance)
        )
        .is_err());
    }

    #[test]
    fn replacement_host_reuses_generation_but_rejects_previous_overlay_identity() {
        let fixture = Fixture::new();
        let _lock = crate::lock_recovery::acquire(&fixture.directory).unwrap();
        let registry = Arc::new(Mutex::new(devices::Registry::new(
            fixture.directory.join("devices.json"),
        )));
        let first_state = Arc::new(Mutex::new(crate::session::Session::default()));
        first_state
            .lock()
            .unwrap()
            .start_with_policy(Instant::now(), "controller", "old", true)
            .unwrap();
        let first_server = start(
            &fixture.directory,
            state(),
            None,
            Arc::clone(&registry),
            first_state,
        )
        .unwrap();
        let old = request(&fixture.directory, "session-status", None).unwrap();
        drop(first_server);
        let replacement = Arc::new(Mutex::new(crate::session::Session::default()));
        replacement
            .lock()
            .unwrap()
            .start_with_policy(Instant::now(), "controller", "new", true)
            .unwrap();
        let _server = start(
            &fixture.directory,
            state(),
            None,
            registry,
            Arc::clone(&replacement),
        )
        .unwrap();
        let current = request(&fixture.directory, "session-status", None).unwrap();
        assert_eq!(old["generation"], current["generation"]);
        assert_ne!(old["instance"], current["instance"]);
        assert!(request_with_generation(
            &fixture.directory,
            "take-control",
            None,
            old["generation"].as_u64(),
            old["instance"].as_str()
        )
        .is_err());
        assert!(replacement.lock().unwrap().owned_by("controller", "new"));
        let socket = fixture.directory.join("owner/control.sock");
        for generation in [json!(0), json!(-1), json!(1.5), json!("1"), Value::Null] {
            let mut stream = UnixStream::connect(&socket).unwrap();
            write_message(&mut stream, &json!({"op":"take-control", "instance":current["instance"], "generation":generation})).unwrap();
            assert_eq!(
                read_message(&mut stream, RESPONSE_LIMIT).unwrap()["ok"],
                false
            );
            assert!(replacement.lock().unwrap().owned_by("controller", "new"));
        }
        request_with_generation(
            &fixture.directory,
            "take-control",
            None,
            current["generation"].as_u64(),
            current["instance"].as_str(),
        )
        .unwrap();
        assert!(!replacement.lock().unwrap().owned_by("controller", "new"));
        assert!(replacement.lock().unwrap().lock_on_disconnect());
    }

    #[test]
    fn takeover_preserves_default_exit_lock_and_rejects_idle_or_stale_generation() {
        let mut state = crate::session::Session::default();
        assert!(state.take_back_control(0).is_err());
        state
            .start_with_policy(Instant::now(), "controller", "lease", true)
            .unwrap();
        let generation = state.generation();
        assert!(state.take_back_control(generation + 1).is_err());
        assert!(state.owned_by("controller", "lease"));
        state.take_back_control(generation).unwrap();
        assert!(state.lock_on_disconnect());
        assert!(state.needs_lock());
        assert!(!state.owned_by("controller", "lease"));
        assert!(!state.can_resume("controller", "lease"));
        state.acknowledge_lock();
        assert!(!state.can_resume("controller", "lease"));
        assert!(state.can_start("controller"));
        state
            .start_with_policy(Instant::now(), "controller", "fresh-manual-session", true)
            .unwrap();
        assert!(state.owned_by("controller", "fresh-manual-session"));
        assert!(!state.can_resume("controller", "lease"));
    }

    #[test]
    fn unsafe_owner_directory_and_socket_are_not_repaired_or_followed() {
        let fixture = Fixture::new();
        let registry = Arc::new(Mutex::new(devices::Registry::new(
            fixture.directory.join("devices.json"),
        )));
        let directory = fixture.directory.join("owner");
        fs::create_dir(&directory).unwrap();
        fs::set_permissions(&directory, fs::Permissions::from_mode(0o755)).unwrap();
        assert!(start(
            &fixture.directory,
            state(),
            None,
            Arc::clone(&registry),
            Arc::new(Mutex::new(crate::session::Session::default()))
        )
        .is_err());
        fs::set_permissions(&directory, fs::Permissions::from_mode(0o700)).unwrap();
        fs::write(directory.join("control.sock"), "keep this file").unwrap();
        assert!(start(
            &fixture.directory,
            state(),
            None,
            Arc::clone(&registry),
            Arc::new(Mutex::new(crate::session::Session::default()))
        )
        .is_err());
        assert_eq!(
            fs::read_to_string(directory.join("control.sock")).unwrap(),
            "keep this file"
        );
        fs::remove_dir_all(&directory).unwrap();
        symlink("/tmp", &directory).unwrap();
        assert!(start(
            &fixture.directory,
            state(),
            None,
            registry,
            Arc::new(Mutex::new(crate::session::Session::default()))
        )
        .is_err());
    }

    #[test]
    fn framing_rejects_oversized_truncated_and_trailing_messages() {
        for bytes in [
            vec![b'x'; REQUEST_LIMIT + 1],
            b"{}\n{}\n".to_vec(),
            b"{\"op\":\"status\"}".to_vec(),
        ] {
            let (mut reader, mut writer) = UnixStream::pair().unwrap();
            writer.write_all(&bytes).unwrap();
            writer.shutdown(Shutdown::Write).unwrap();
            assert!(read_message(&mut reader, REQUEST_LIMIT).is_err());
        }
    }

    #[test]
    fn slow_bytes_cannot_extend_absolute_read_deadline() {
        let (mut reader, mut writer) = UnixStream::pair().unwrap();
        let writer = thread::spawn(move || {
            for _ in 0..70 {
                if writer.write_all(b" ").is_err() {
                    break;
                }
                thread::sleep(Duration::from_millis(50));
            }
        });
        let started = Instant::now();
        assert!(read_message(&mut reader, REQUEST_LIMIT).is_err());
        assert!(started.elapsed() < Duration::from_secs(3));
        drop(reader);
        writer.join().unwrap();
    }
}
