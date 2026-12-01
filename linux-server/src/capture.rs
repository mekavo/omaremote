use std::io::{self, BufRead, BufReader, Read};
use std::process::{Child, Command, ExitStatus, Stdio};
use std::sync::{Arc, Condvar, Mutex};
use std::thread::JoinHandle;
use std::time::Duration;

const MAX_FRAME_BYTES: usize = 16 * 1024 * 1024;

fn reap_output(mut child: Child) -> io::Result<(ExitStatus, Vec<u8>)> {
    let mut bytes = Vec::with_capacity(MAX_FRAME_BYTES + 1);
    let read_result = match child.stdout.take() {
        Some(stdout) => stdout
            .take((MAX_FRAME_BYTES + 1) as u64)
            .read_to_end(&mut bytes),
        None => Err(io::Error::other("capture stdout pipe unavailable")),
    };
    let status_result = child.wait();
    if let Err(error) = read_result {
        let _ = status_result;
        return Err(error);
    }
    let status = status_result?;
    Ok((status, bytes))
}

fn run_capture(grim: &std::path::Path) -> io::Result<Vec<u8>> {
    let child = Command::new("timeout")
        .args(["--signal=TERM", "--kill-after=1s", "2s"])
        .arg(grim)
        .args(["-c", "-t", "jpeg", "-q", "72", "-s", "0.75", "-"])
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()?;
    let (status, bytes) = reap_output(child)?;
    if bytes.len() > MAX_FRAME_BYTES {
        return Err(io::Error::other("capture frame too large"));
    }
    if !status.success() {
        return Err(io::Error::other("grim failed or timed out"));
    }
    if bytes.is_empty() {
        return Err(io::Error::other("capture frame empty"));
    }
    Ok(bytes)
}

pub fn frame() -> io::Result<Vec<u8>> {
    run_capture(std::path::Path::new("grim"))
}

// One replaceable frame, never a queue: a slower connection receives the newest
// desktop rather than replaying seconds of obsolete frames.
#[derive(Default)]
struct Latest {
    frame: Option<Vec<u8>>,
    ended: bool,
}

pub struct LiveCapture {
    child: Child,
    latest: Arc<(Mutex<Latest>, Condvar)>,
    reader: Option<JoinHandle<()>>,
}

fn read_mjpeg(reader: &mut impl BufRead) -> io::Result<Vec<u8>> {
    let mut length = None;
    let mut header_bytes = 0;
    loop {
        let mut line = Vec::new();
        let count = reader.take(4097).read_until(b'\n', &mut line)?;
        header_bytes += count;
        if count == 0 || line.len() > 4096 || header_bytes > 8192 {
            return Err(io::Error::other("invalid capture frame header"));
        }
        if line == b"\r\n" && length.is_some() {
            break;
        }
        let line =
            std::str::from_utf8(&line).map_err(|_| io::Error::other("non-ASCII capture header"))?;
        if let Some((key, value)) = line.split_once(':') {
            if key.eq_ignore_ascii_case("Content-Length") {
                if length.is_some() {
                    return Err(io::Error::other("duplicate capture length"));
                }
                let size = value
                    .trim()
                    .parse::<usize>()
                    .map_err(|_| io::Error::other("invalid capture length"))?;
                if !(4..=MAX_FRAME_BYTES).contains(&size) {
                    return Err(io::Error::other("capture frame outside size limit"));
                }
                length = Some(size);
            }
        }
    }
    let mut frame = vec![0; length.unwrap()];
    reader.read_exact(&mut frame)?;
    if !frame.starts_with(&[0xff, 0xd8]) || !frame.ends_with(&[0xff, 0xd9]) {
        return Err(io::Error::other("invalid capture JPEG"));
    }
    Ok(frame)
}

impl LiveCapture {
    pub fn start() -> io::Result<Self> {
        let local = std::env::current_exe()?.with_file_name("wf-recorder");
        let program = if local.is_file() {
            local
        } else {
            "wf-recorder".into()
        };
        let monitors = Command::new("timeout")
            .args(["--kill-after=1s", "2s", "hyprctl", "monitors", "-j"])
            .output()?;
        if !monitors.status.success() {
            return Err(io::Error::other("cannot query capture output"));
        }
        let outputs: serde_json::Value = serde_json::from_slice(&monitors.stdout)?;
        let outputs: Vec<_> = outputs
            .as_array()
            .ok_or_else(|| io::Error::other("invalid output list"))?
            .iter()
            .filter(|o| o["disabled"] != true)
            .collect();
        if outputs.len() != 1 || outputs[0]["transform"].as_i64() != Some(0) {
            return Err(io::Error::other(
                "live capture currently requires one unrotated output",
            ));
        }
        let output = outputs[0];
        let name = output["name"]
            .as_str()
            .filter(|name| !name.starts_with('-'))
            .ok_or_else(|| io::Error::other("missing capture output name"))?;
        let scale = output["scale"].as_f64().unwrap_or(0.0);
        let dimension = |key: &str| -> io::Result<u32> {
            let size = output[key].as_f64().unwrap_or(0.0) / scale * 0.75;
            if !size.is_finite() || !(2.0..=16384.0).contains(&size) {
                return Err(io::Error::other("invalid capture geometry"));
            }
            Ok((size / 2.0).round() as u32 * 2)
        };
        let filter = format!("scale={}:{}", dimension("width")?, dimension("height")?);
        let child = Command::new(program)
            .args([
                "-o",
                name,
                "-D",
                "-r",
                "30",
                "-y",
                "-c",
                "mjpeg",
                "-m",
                "mpjpeg",
                "-x",
                "yuvj420p",
                "-F",
                &filter,
                "-f",
                "/dev/stdout",
            ])
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::null())
            .spawn()?;
        Self::from_child(child)
    }

    fn from_child(mut child: Child) -> io::Result<Self> {
        let stdout = child
            .stdout
            .take()
            .ok_or_else(|| io::Error::other("capture pipe missing"))?;
        let latest = Arc::new((Mutex::new(Latest::default()), Condvar::new()));
        let shared = Arc::clone(&latest);
        let reader = std::thread::spawn(move || {
            let mut input = BufReader::new(stdout);
            while let Ok(frame) = read_mjpeg(&mut input) {
                let (mutex, ready) = &*shared;
                let Ok(mut latest) = mutex.lock() else { return };
                latest.frame = Some(frame);
                ready.notify_one();
            }
            let (mutex, ready) = &*shared;
            if let Ok(mut latest) = mutex.lock() {
                latest.ended = true;
                ready.notify_one();
            }
        });
        Ok(Self {
            child,
            latest,
            reader: Some(reader),
        })
    }

    pub fn frame(&self) -> io::Result<Vec<u8>> {
        let (mutex, ready) = &*self.latest;
        let latest = mutex
            .lock()
            .map_err(|_| io::Error::other("capture state unavailable"))?;
        let (mut latest, _) = ready
            .wait_timeout_while(latest, Duration::from_secs(3), |s| {
                s.frame.is_none() && !s.ended
            })
            .map_err(|_| io::Error::other("capture state unavailable"))?;
        latest
            .frame
            .take()
            .ok_or_else(|| io::Error::other("live capture stopped or timed out"))
    }
}

impl Drop for LiveCapture {
    fn drop(&mut self) {
        let _ = self.child.kill();
        let _ = self.child.wait();
        if let Some(reader) = self.reader.take() {
            let _ = reader.join();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;
    use std::os::unix::fs::PermissionsExt;
    use std::path::{Path, PathBuf};
    use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

    #[test]
    fn multipart_capture_rejects_bad_lengths_truncation_and_invalid_jpeg() {
        let bytes = b"--ffmpeg\r\nContent-Length: 4\r\n\r\n\xff\xd8\xff\xd9".as_slice();
        assert_eq!(
            read_mjpeg(&mut std::io::Cursor::new(bytes)).unwrap(),
            [0xff, 0xd8, 0xff, 0xd9]
        );
        for bytes in [
            b"Content-Length: 16777217\r\n\r\n".as_slice(),
            b"Content-Length: 4\r\nContent-Length: 4\r\n\r\nxxxx",
            b"Content-Length: 4\r\n\r\nxxx",
            b"Content-Length: 4\r\n\r\nxxxx",
            b"Content-Length: -1\r\n\r\n",
        ] {
            assert!(read_mjpeg(&mut std::io::Cursor::new(bytes)).is_err());
        }
        assert!(read_mjpeg(&mut std::io::Cursor::new(vec![b'x'; 9000])).is_err());
    }

    #[test]
    fn persistent_capture_replaces_obsolete_frames_and_reaps_child() {
        let fixture = Fixture::new();
        let program = fixture.grim("#!/bin/sh\nprintf 'Content-Length: 5\\r\\n\\r\\n\\377\\330a\\377\\331\\r\\nContent-Length: 5\\r\\n\\r\\n\\377\\330b\\377\\331'\n");
        let child = Command::new("/bin/sh")
            .arg(program)
            .stdout(Stdio::piped())
            .spawn()
            .unwrap();
        let pid = child.id();
        let capture = LiveCapture::from_child(child).unwrap();
        std::thread::sleep(Duration::from_millis(100));
        assert_eq!(capture.frame().unwrap(), [0xff, 0xd8, b'b', 0xff, 0xd9]);
        assert!(capture.frame().is_err());
        drop(capture);
        assert!(!Path::new("/proc").join(pid.to_string()).exists());
    }

    #[test]
    fn persistent_capture_timeout_and_drop_terminate_hung_child() {
        let child = Command::new("sleep")
            .arg("30")
            .stdout(Stdio::piped())
            .spawn()
            .unwrap();
        let pid = child.id();
        let capture = LiveCapture::from_child(child).unwrap();
        let started = Instant::now();
        assert!(capture.frame().is_err());
        drop(capture);
        assert!(started.elapsed() < Duration::from_secs(5));
        assert!(!Path::new("/proc").join(pid.to_string()).exists());
    }

    struct Fixture {
        directory: PathBuf,
    }

    impl Fixture {
        fn new() -> Self {
            let nonce = SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .unwrap()
                .as_nanos();
            let directory = std::env::temp_dir()
                .join(format!("omaremote-capture-{}-{nonce}", std::process::id()));
            fs::create_dir(&directory).unwrap();
            Self { directory }
        }

        fn path(&self, name: &str) -> PathBuf {
            self.directory.join(name)
        }

        fn grim(&self, script: &str) -> PathBuf {
            let grim = self.path("grim");
            fs::write(&grim, script).unwrap();
            fs::set_permissions(&grim, fs::Permissions::from_mode(0o700)).unwrap();
            grim
        }
    }

    impl Drop for Fixture {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.directory);
        }
    }

    #[test]
    fn success_preserves_grim_arguments_and_output() {
        let fixture = Fixture::new();
        let args_path = fixture.path("args");
        let grim = fixture.grim(&format!(
            "#!/bin/sh\nprintf '%s\\n' \"$*\" > '{}'\nprintf 'jpeg-data'\n",
            args_path.display()
        ));
        assert_eq!(run_capture(&grim).unwrap(), b"jpeg-data");
        assert_eq!(
            fs::read_to_string(args_path).unwrap().trim(),
            "-c -t jpeg -q 72 -s 0.75 -"
        );
    }

    #[test]
    fn oversized_stdout_is_rejected_after_child_reap() {
        let fixture = Fixture::new();
        let grim = fixture.grim("#!/bin/sh\nexec head -c 16777217 /dev/zero\n");
        assert!(run_capture(&grim).is_err());
        assert!(grim.exists());
    }

    #[test]
    fn hung_capture_is_bounded_and_child_is_reaped() {
        let fixture = Fixture::new();
        let pid_path = fixture.path("pid");
        let grim = fixture.grim(&format!(
            "#!/bin/sh\nprintf '%s\\n' \"$$\" > '{}'\nexec sleep 10\n",
            pid_path.display()
        ));
        let started = Instant::now();
        assert!(run_capture(&grim).is_err());
        assert!(started.elapsed() < Duration::from_secs(6));
        let pid = fs::read_to_string(&pid_path).unwrap();
        assert!(!Path::new("/proc").join(pid.trim()).exists());
    }

    #[test]
    fn empty_and_nonzero_capture_are_rejected() {
        let empty = Fixture::new();
        let empty_grim = empty.grim("#!/bin/sh\nexit 0\n");
        assert!(run_capture(&empty_grim).is_err());

        let nonzero = Fixture::new();
        let nonzero_grim = nonzero.grim("#!/bin/sh\nprintf 'partial'\nexit 7\n");
        assert!(run_capture(&nonzero_grim).is_err());
    }
}
