//! Session-owned WebRTC worker. Signaling travels only through the host's
//! authenticated API; credentials reach the worker through a private pipe.
use serde_json::{json, Value};
use std::fs;
use std::io::{self, BufRead, BufReader, Read, Write};
use std::os::fd::AsRawFd;
use std::os::unix::process::CommandExt;
use std::path::PathBuf;
use std::process::{Child, ChildStdin, Command, Stdio};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{self, Receiver};
use std::sync::{Arc, OnceLock};
use std::thread::JoinHandle;
use std::time::{Duration, Instant};

const MESSAGE_LIMIT: usize = 131072;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum VideoQualityProfile {
    Balanced,
    TextClarity,
    SaveData,
}

impl VideoQualityProfile {
    pub fn parse(value: Option<&str>) -> io::Result<Self> {
        match value.unwrap_or("balanced") {
            "balanced" => Ok(Self::Balanced),
            "text_clarity" => Ok(Self::TextClarity),
            "save_data" => Ok(Self::SaveData),
            _ => Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "invalid video quality profile",
            )),
        }
    }

    pub fn as_str(self) -> &'static str {
        match self {
            Self::Balanced => "balanced",
            Self::TextClarity => "text_clarity",
            Self::SaveData => "save_data",
        }
    }
}

pub fn launch_permit() -> io::Result<crate::connections::WorkerPermit> {
    static LIMIT: OnceLock<crate::connections::WorkerLimit> = OnceLock::new();
    LIMIT
        .get_or_init(|| crate::connections::WorkerLimit::new(1))
        .acquire()
        .ok_or_else(|| io::Error::new(io::ErrorKind::WouldBlock, "media startup in progress"))
}

type SpawnRequest = (Command, mpsc::SyncSender<io::Result<Child>>);

fn spawn_worker(command: Command) -> io::Result<Child> {
    // PDEATHSIG follows the spawning thread. HTTP workers are short-lived;
    // a process-lifetime owner must create their surviving media children.
    static SPAWNER: OnceLock<mpsc::SyncSender<SpawnRequest>> = OnceLock::new();
    let spawner = SPAWNER.get_or_init(|| {
        let (sender, receiver) = mpsc::sync_channel::<SpawnRequest>(4);
        std::thread::spawn(move || {
            while let Ok((mut command, reply)) = receiver.recv() {
                if let Err(result) = reply.send(command.spawn()) {
                    if let Ok(mut child) = result.0 {
                        let _ = child.kill();
                        let _ = child.wait();
                    }
                }
            }
        });
        sender
    });
    let (sender, receiver) = mpsc::sync_channel(1);
    spawner
        .try_send((command, sender))
        .map_err(|_| io::Error::new(io::ErrorKind::WouldBlock, "media launcher busy"))?;
    receiver
        .recv()
        .map_err(|_| io::Error::other("media launcher unavailable"))?
}

pub fn run_recorder(arguments: &[String]) -> io::Result<()> {
    let parent = arguments
        .first()
        .and_then(|v| v.parse::<libc::pid_t>().ok())
        .filter(|v| *v > 1)
        .ok_or_else(|| io::Error::other("invalid recorder parent"))?;
    let program = arguments
        .get(1)
        .filter(|v| std::path::Path::new(v).is_absolute())
        .ok_or_else(|| io::Error::other("invalid recorder executable"))?;
    unsafe {
        if libc::prctl(libc::PR_SET_PDEATHSIG, libc::SIGKILL) != 0 {
            return Err(io::Error::last_os_error());
        }
        if libc::getppid() != parent {
            return Err(io::Error::other("recorder parent exited"));
        }
    }
    Err(Command::new(program).args(&arguments[2..]).exec())
}

fn scaled_dimension(pixels: f64, scale: f64) -> io::Result<u32> {
    let size = pixels / scale * crate::CAPTURE_SCALE;
    if !size.is_finite() || !(2.0..=4096.0).contains(&size) {
        return Err(io::Error::other("invalid media geometry"));
    }
    Ok((size / 2.0).round() as u32 * 2)
}
pub fn managed_dimensions(layout: crate::display::Layout) -> io::Result<(u32, u32)> {
    let scale = layout.scale as f64 / 100.0;
    Ok((
        scaled_dimension(layout.width as f64, scale)?,
        scaled_dimension(layout.height as f64, scale)?,
    ))
}
fn local_media_endpoint(bind: std::net::SocketAddr) -> std::net::SocketAddr {
    if bind.ip().is_unspecified() {
        std::net::SocketAddr::new(
            if bind.is_ipv4() {
                std::net::Ipv4Addr::LOCALHOST.into()
            } else {
                std::net::Ipv6Addr::LOCALHOST.into()
            },
            bind.port(),
        )
    } else {
        bind
    }
}

pub fn configuration(
    selected: Option<&crate::display::Output>,
    bind: Option<std::net::SocketAddr>,
) -> io::Result<Value> {
    let args: Vec<_> = std::env::args().collect();
    let option = |key| args.windows(2).find(|v| v[0] == key).map(|v| v[1].as_str());
    let cert = option("--tls-cert").ok_or_else(|| io::Error::other("media requires TLS"))?;
    let fingerprint = crate::tls::fingerprint(std::path::Path::new(cert))?
        .replace(':', "")
        .to_ascii_lowercase();
    let endpoint =
        local_media_endpoint(bind.ok_or_else(|| io::Error::other("media listener unavailable"))?);
    let output = Command::new("timeout")
        .args(["--kill-after=1s", "2s", "hyprctl", "monitors", "-j"])
        .output()?;
    if !output.status.success() {
        return Err(io::Error::other("media output query failed"));
    }
    let outputs: Value = serde_json::from_slice(&output.stdout)?;
    let outputs: Vec<_> = outputs
        .as_array()
        .ok_or_else(|| io::Error::other("invalid output list"))?
        .iter()
        .filter(|v| v["disabled"] != true)
        .filter(|v| selected.is_none_or(|s| v["name"].as_str() == Some(s.name.as_str())))
        .collect();
    if outputs.len() != 1 || outputs[0]["transform"].as_i64() != Some(0) {
        return Err(io::Error::other("media requires one unrotated output"));
    }
    let output = outputs[0];
    if selected.is_some_and(|s| {
        output["width"].as_u64() != Some(s.layout.width as u64)
            || output["height"].as_u64() != Some(s.layout.height as u64)
            || output["scale"].as_f64() != Some(s.layout.scale as f64 / 100.0)
    }) {
        return Err(io::Error::other("managed display geometry changed"));
    }
    let name = output["name"]
        .as_str()
        .filter(|v| !v.is_empty() && v.len() <= 128 && !v.starts_with('-'))
        .ok_or_else(|| io::Error::other("invalid output name"))?;
    let scale = output["scale"].as_f64().unwrap_or(0.0);
    let dimension = |key: &str| -> io::Result<u32> {
        scaled_dimension(output[key].as_f64().unwrap_or(0.0), scale)
    };
    let local = std::env::current_exe()?.with_file_name("wf-recorder");
    let recorder = if local.is_file() {
        local
    } else {
        std::env::split_paths(&std::env::var_os("PATH").unwrap_or_default())
            .map(|p| p.join("wf-recorder"))
            .find(|p| p.is_file())
            .ok_or_else(|| io::Error::other("wf-recorder required for media"))?
    };
    let logical_width = output["width"].as_f64().unwrap_or(0.0) / scale;
    let logical_height = output["height"].as_f64().unwrap_or(0.0) / scale;
    Ok(
        json!({"endpoint":endpoint.to_string(),"fingerprint":fingerprint,"output":name,
        "width":dimension("width")?,"height":dimension("height")?,"origin_x":output["x"],"origin_y":output["y"],
        "cursor_source":{"origin_x":output["x"],"origin_y":output["y"],"logical_width":logical_width,"logical_height":logical_height},
        "recorder":recorder,"host_executable":format!("/proc/{}/exe", std::process::id())}),
    )
}

pub struct Media {
    child: Option<Child>,
    reaped: Arc<AtomicBool>,
    input: ChildStdin,
    events: Receiver<Value>,
    failed: Arc<AtomicBool>,
    reader: Option<JoinHandle<()>>,
    answered: bool,
    connected: Arc<AtomicBool>,
    started: Instant,
    deferred: Option<Value>,
}

pub fn validate_signal(value: &Value) -> io::Result<()> {
    let valid = match value["type"].as_str() {
        Some("answer") => value["sdp"]
            .as_str()
            .is_some_and(|v| !v.is_empty() && v.len() <= 65536 && !v.contains('\0')),
        Some("candidate") => {
            value["line"].as_u64().is_some_and(|v| v <= 15)
                && value["candidate"]
                    .as_str()
                    .is_some_and(|v| v.len() <= 4096 && !v.contains(['\r', '\n', '\0']))
        }
        _ => false,
    };
    if valid {
        Ok(())
    } else {
        Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "invalid media signal",
        ))
    }
}

fn helper_path() -> io::Result<PathBuf> {
    let args: Vec<_> = std::env::args().collect();
    let path = args
        .windows(2)
        .find(|v| v[0] == "--media-helper")
        .map(|v| PathBuf::from(&v[1]))
        .unwrap_or(std::env::current_exe()?.with_file_name("omaremote-media.py"));
    crate::state_paths::validate_parent_chain(&path)?;
    let file = fs::File::open(&path)?;
    crate::state_paths::validate_public_file(&file, "invalid media helper")?;
    Ok(path)
}

impl Media {
    pub fn start(mut config: Value, reaped: Arc<AtomicBool>) -> io::Result<Self> {
        let path = helper_path()?;
        let profile = VideoQualityProfile::parse(config["video_quality_profile"].as_str())?;
        config["video_quality_profile"] = json!(profile.as_str());
        // Configuration is bounded and written once, never arguments/env/logs.
        config["protocol"] = json!(1);
        let parent = std::process::id();
        let mut command = Command::new("python3");
        command
            .arg("-I") // Ignore Python startup/path injection; keep protocol guards unconditional too.
            .arg(path)
            .process_group(0)
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::null());
        // Async-signal-safe Linux calls only between fork and exec. A killed
        // host cannot leave its media worker running; cover the fork race too.
        unsafe {
            command.pre_exec(move || {
                if libc::prctl(libc::PR_SET_PDEATHSIG, libc::SIGKILL) != 0 {
                    return Err(io::Error::last_os_error());
                }
                if libc::getppid() != parent as libc::pid_t {
                    libc::_exit(1);
                }
                Ok(())
            });
        }
        let mut child = spawn_worker(command)?;
        reaped.store(false, Ordering::Release);
        let (Some(input), Some(output)) = (child.stdin.take(), child.stdout.take()) else {
            stop_and_reap(child, reaped);
            return Err(io::Error::other("media pipes unavailable"));
        };
        let (sender, events) = mpsc::sync_channel(64);
        let failed = Arc::new(AtomicBool::new(false));
        let connected = Arc::new(AtomicBool::new(false));
        let reader_connected = Arc::clone(&connected);
        let reader_failed = Arc::clone(&failed);
        let reader = std::thread::spawn(move || {
            let mut output = BufReader::new(output);
            loop {
                let mut bytes = Vec::new();
                match output
                    .by_ref()
                    .take((MESSAGE_LIMIT + 1) as u64)
                    .read_until(b'\n', &mut bytes)
                {
                    Ok(_)
                        if !bytes.is_empty()
                            && bytes.len() <= MESSAGE_LIMIT
                            && bytes.ends_with(b"\n") => {}
                    _ => break,
                }
                let Ok(value) = serde_json::from_slice::<Value>(&bytes) else {
                    break;
                };
                if !matches!(
                    value["type"].as_str(),
                    Some("ready" | "offer" | "candidate" | "state")
                ) {
                    break;
                }
                if value["type"] == "state" && value["state"] == "failed" {
                    reader_failed.store(true, Ordering::Release);
                }
                if value["type"] == "state" && value["state"] == "connected" {
                    reader_connected.store(true, Ordering::Release);
                }
                if sender.try_send(value).is_err() {
                    break;
                }
            }
            reader_failed.store(true, Ordering::Release);
        });
        let mut media = Self {
            child: Some(child),
            reaped,
            input,
            events,
            failed,
            reader: Some(reader),
            answered: false,
            connected,
            started: Instant::now(),
            deferred: None,
        };
        let fd = media.input.as_raw_fd();
        unsafe {
            let flags = libc::fcntl(fd, libc::F_GETFL);
            if flags < 0 || libc::fcntl(fd, libc::F_SETFL, flags | libc::O_NONBLOCK) < 0 {
                return Err(io::Error::last_os_error());
            }
        }
        media.write(&config)?;
        let ready = media
            .events
            .recv_timeout(Duration::from_secs(4))
            .map_err(|_| io::Error::other("media worker not ready"))?;
        if ready["type"] != "ready"
            || ready["video_quality_profile"].as_str() != Some(profile.as_str())
        {
            return Err(io::Error::other("media worker setup failed"));
        }
        Ok(media)
    }

    fn write(&mut self, value: &Value) -> io::Result<()> {
        let mut bytes = serde_json::to_vec(value)?;
        bytes.push(b'\n');
        if bytes.len() > MESSAGE_LIMIT {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "media message too large",
            ));
        }
        let deadline = Instant::now() + Duration::from_secs(2);
        let result = (|| {
            let mut offset = 0;
            while offset < bytes.len() {
                let remaining =
                    deadline
                        .checked_duration_since(Instant::now())
                        .ok_or_else(|| {
                            io::Error::new(io::ErrorKind::TimedOut, "media pipe timed out")
                        })?;
                let mut poll = libc::pollfd {
                    fd: self.input.as_raw_fd(),
                    events: libc::POLLOUT,
                    revents: 0,
                };
                let ready = unsafe {
                    libc::poll(&mut poll, 1, remaining.as_millis().clamp(1, 2000) as i32)
                };
                if ready < 0 && io::Error::last_os_error().kind() == io::ErrorKind::Interrupted {
                    continue;
                }
                if ready <= 0 {
                    return Err(io::Error::new(
                        io::ErrorKind::TimedOut,
                        "media pipe unavailable",
                    ));
                }
                match self.input.write(&bytes[offset..]) {
                    Ok(0) => {
                        return Err(io::Error::new(
                            io::ErrorKind::WriteZero,
                            "media pipe closed",
                        ))
                    }
                    Ok(n) => offset += n,
                    Err(e)
                        if matches!(
                            e.kind(),
                            io::ErrorKind::WouldBlock | io::ErrorKind::Interrupted
                        ) => {}
                    Err(e) => return Err(e),
                }
            }
            Ok(())
        })();
        if result.is_err() {
            self.failed.store(true, Ordering::Release);
        }
        result
    }

    pub fn signal(&mut self, value: &Value) -> io::Result<()> {
        validate_signal(value)?;
        let answer = value["type"] == "answer";
        if answer && self.answered {
            return Err(io::Error::new(
                io::ErrorKind::AlreadyExists,
                "media answer already set",
            ));
        }
        self.write(value)?;
        self.answered |= answer;
        Ok(())
    }

    pub fn events(&mut self) -> Vec<Value> {
        let mut values = Vec::new();
        let mut bytes = 2;
        while let Some(value) = self.deferred.take().or_else(|| self.events.try_recv().ok()) {
            let size = value.to_string().len() + 1;
            if size > MESSAGE_LIMIT - 2 {
                self.failed.store(true, Ordering::Release);
                break;
            }
            if bytes + size > MESSAGE_LIMIT {
                self.deferred = Some(value);
                break;
            }
            bytes += size;
            values.push(value);
        }
        values
    }

    pub fn unhealthy(&mut self) -> bool {
        self.failed.load(Ordering::Acquire)
            || (!self.connected.load(Ordering::Acquire)
                && self.started.elapsed() > Duration::from_secs(15))
            || !matches!(self.child.as_mut().map(Child::try_wait), Some(Ok(None)))
    }
}

fn stop_and_reap(mut child: Child, reaped: Arc<AtomicBool>) {
    // Child::kill honors cached wait status and avoids PID reuse hazards.
    // The recorder's parent-death signal tracks the worker.
    let _ = child.kill();
    let deadline = Instant::now() + Duration::from_secs(1);
    while Instant::now() < deadline {
        match child.try_wait() {
            Ok(Some(_)) => {
                reaped.store(true, Ordering::Release);
                return;
            }
            Ok(None) => std::thread::sleep(Duration::from_millis(5)),
            Err(_) => break,
        }
    }
    // Keep the session mutex bounded if a driver stalls process termination.
    // A ticket can only confirm cancellation after wait actually succeeds.
    std::thread::spawn(move || {
        if child.wait().is_ok() {
            reaped.store(true, Ordering::Release);
        }
    });
}

impl Drop for Media {
    fn drop(&mut self) {
        if let Some(child) = self.child.take() {
            stop_and_reap(child, Arc::clone(&self.reaped));
        }
        if let Some(reader) = self.reader.take() {
            if reader.is_finished() {
                let _ = reader.join();
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn local_media_endpoint_uses_the_assigned_port_and_address_family() {
        let listener = std::net::TcpListener::bind("0.0.0.0:0").unwrap();
        let bound = listener.local_addr().unwrap();
        assert_ne!(bound.port(), 0);
        assert_eq!(
            local_media_endpoint(bound),
            format!("127.0.0.1:{}", bound.port()).parse().unwrap(),
        );
        assert_eq!(
            local_media_endpoint("[::]:47991".parse().unwrap()),
            "[::1]:47991".parse().unwrap(),
        );
        let explicit = "192.0.2.10:47991".parse().unwrap();
        assert_eq!(local_media_endpoint(explicit), explicit);
    }

    #[test]
    fn concurrent_media_startup_is_bounded() {
        let first = launch_permit().unwrap();
        assert!(launch_permit().is_err());
        drop(first);
        assert!(launch_permit().is_ok());
    }
    #[test]
    fn oversized_answer_does_not_consume_the_answer_slot() {
        let mut child = Command::new("cat")
            .stdin(Stdio::piped())
            .stdout(Stdio::null())
            .spawn()
            .unwrap();
        let input = child.stdin.take().unwrap();
        let (_, events) = std::sync::mpsc::channel();
        let mut media = Media {
            child: Some(child),
            reaped: Arc::new(AtomicBool::new(false)),
            input,
            events,
            failed: Arc::new(AtomicBool::new(false)),
            reader: None,
            answered: false,
            connected: Arc::new(AtomicBool::new(false)),
            started: Instant::now(),
            deferred: None,
        };

        let oversized = json!({"type":"answer", "sdp":"\n".repeat(65536)});
        assert_eq!(
            media.signal(&oversized).unwrap_err().kind(),
            io::ErrorKind::InvalidInput
        );
        assert!(!media.failed.load(Ordering::Acquire));
        let corrected = json!({"type":"answer", "sdp":"corrected"});
        assert!(media.signal(&corrected).is_ok());
        assert_eq!(
            media.signal(&corrected).unwrap_err().kind(),
            io::ErrorKind::AlreadyExists
        );
    }

    #[test]
    fn signals_are_bounded_and_only_answers_and_candidates_are_accepted() {
        assert!(validate_signal(&json!({"type":"answer","sdp":"synthetic"})).is_ok());
        assert!(validate_signal(&json!({"type":"candidate","line":0,"candidate":""})).is_ok());
        for v in [
            json!({"type":"input"}),
            json!({"type":"answer","sdp":"x".repeat(65537)}),
            json!({"type":"candidate","line":16,"candidate":"candidate"}),
            json!({"type":"candidate","line":0,"candidate":"injected\r\n"}),
        ] {
            assert!(validate_signal(&v).is_err());
        }
    }
}
