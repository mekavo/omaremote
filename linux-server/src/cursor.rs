//! Read-only native cursor tracking for shared desktop capture.
//!
//! This deliberately uses Hyprland's command socket rather than `hyprctl`:
//! polling must not spawn a process or hold the session mutex.  A failed read
//! is simply a missing sample; it never affects the media or input paths.
use serde_json::Value;
use std::io::{self, Read, Write};
use std::os::unix::fs::{FileTypeExt, MetadataExt};
use std::os::unix::io::{AsRawFd, FromRawFd};
use std::os::unix::net::UnixStream;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::thread::JoinHandle;
use std::time::Duration;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Point {
    pub x: u32,
    pub y: u32,
}

#[derive(Clone, Copy)]
struct Source {
    origin_x: f64,
    origin_y: f64,
    logical_width: f64,
    logical_height: f64,
    width: u32,
    height: u32,
}

fn source(config: &Value) -> io::Result<Source> {
    let v = &config["cursor_source"];
    Ok(Source {
        origin_x: v["origin_x"]
            .as_f64()
            .ok_or_else(|| io::Error::other("invalid cursor source"))?,
        origin_y: v["origin_y"]
            .as_f64()
            .ok_or_else(|| io::Error::other("invalid cursor source"))?,
        logical_width: v["logical_width"]
            .as_f64()
            .filter(|v| v.is_finite() && *v > 0.0)
            .ok_or_else(|| io::Error::other("invalid cursor source"))?,
        logical_height: v["logical_height"]
            .as_f64()
            .filter(|v| v.is_finite() && *v > 0.0)
            .ok_or_else(|| io::Error::other("invalid cursor source"))?,
        width: config["width"]
            .as_u64()
            .and_then(|v| u32::try_from(v).ok())
            .filter(|v| *v > 0)
            .ok_or_else(|| io::Error::other("invalid cursor geometry"))?,
        height: config["height"]
            .as_u64()
            .and_then(|v| u32::try_from(v).ok())
            .filter(|v| *v > 0)
            .ok_or_else(|| io::Error::other("invalid cursor geometry"))?,
    })
}

#[cfg(test)]
pub fn map_point(config: &Value, x: f64, y: f64) -> io::Result<Option<Point>> {
    let s = source(config)?;
    let fx = (x - s.origin_x) * s.width as f64 / s.logical_width;
    let fy = (y - s.origin_y) * s.height as f64 / s.logical_height;
    if !fx.is_finite()
        || !fy.is_finite()
        || fx < 0.0
        || fy < 0.0
        || fx >= s.width as f64
        || fy >= s.height as f64
    {
        return Ok(None);
    }
    Ok(Some(Point {
        x: (fx.round() as u32).min(s.width - 1),
        y: (fy.round() as u32).min(s.height - 1),
    }))
}

fn socket_path() -> Option<PathBuf> {
    let runtime = std::env::var_os("XDG_RUNTIME_DIR")?;
    let instance = std::env::var_os("HYPRLAND_INSTANCE_SIGNATURE")?;
    if instance.is_empty()
        || instance.len() > 128
        || !instance
            .to_string_lossy()
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
    {
        return None;
    }
    Some(
        PathBuf::from(runtime)
            .join("hypr")
            .join(instance)
            .join(".socket.sock"),
    )
}

fn read_once(source: Source) -> io::Result<Option<Point>> {
    let path = socket_path()
        .ok_or_else(|| io::Error::new(io::ErrorKind::NotFound, "cursor socket unavailable"))?;
    read_from_path(source, &path)
}

fn read_from_path(source: Source, path: &std::path::Path) -> io::Result<Option<Point>> {
    let meta = std::fs::symlink_metadata(path)?;
    let uid = unsafe { libc::geteuid() } as u32;
    let parent = std::fs::symlink_metadata(
        path.parent()
            .ok_or_else(|| io::Error::other("invalid cursor socket path"))?,
    )?;
    if !meta.file_type().is_socket()
        || meta.uid() != uid
        || meta.mode() & 0o022 != 0
        || parent.uid() != uid
        || parent.mode() & 0o022 != 0
    {
        return Err(io::Error::new(
            io::ErrorKind::PermissionDenied,
            "untrusted cursor socket",
        ));
    }
    let mut socket = connect_bounded(path, Duration::from_millis(90))?;
    let mut peer: libc::ucred = unsafe { std::mem::zeroed() };
    let mut peer_len = std::mem::size_of::<libc::ucred>() as libc::socklen_t;
    let peer_ok = unsafe {
        libc::getsockopt(
            socket.as_raw_fd(),
            libc::SOL_SOCKET,
            libc::SO_PEERCRED,
            (&mut peer as *mut libc::ucred).cast(),
            &mut peer_len,
        )
    } == 0;
    if !peer_ok || peer.uid != uid {
        return Err(io::Error::new(
            io::ErrorKind::PermissionDenied,
            "untrusted cursor peer",
        ));
    }
    socket.set_read_timeout(Some(Duration::from_millis(80)))?;
    socket.set_write_timeout(Some(Duration::from_millis(80)))?;
    socket.write_all(b"j/cursorpos")?;
    let deadline = std::time::Instant::now() + Duration::from_millis(90);
    let mut bytes = Vec::with_capacity(256);
    let value: Value = loop {
        let remaining = deadline.saturating_duration_since(std::time::Instant::now());
        if remaining.is_zero() || bytes.len() >= 4096 {
            return Err(io::Error::new(
                io::ErrorKind::TimedOut,
                "cursor response timeout",
            ));
        }
        socket.set_read_timeout(Some(remaining))?;
        let mut chunk = [0u8; 512];
        match socket.read(&mut chunk) {
            Ok(0) => return Err(io::Error::other("incomplete cursor response")),
            Ok(size) => {
                bytes.extend_from_slice(&chunk[..size]);
                if let Ok(value) = serde_json::from_slice(&bytes) {
                    break value;
                }
            }
            Err(error)
                if matches!(
                    error.kind(),
                    io::ErrorKind::WouldBlock | io::ErrorKind::TimedOut
                ) =>
            {
                return Err(io::Error::new(
                    io::ErrorKind::TimedOut,
                    "cursor response timeout",
                ))
            }
            Err(error) => return Err(error),
        }
    };
    let x = value["x"]
        .as_f64()
        .ok_or_else(|| io::Error::other("invalid cursor response"))?;
    let y = value["y"]
        .as_f64()
        .ok_or_else(|| io::Error::other("invalid cursor response"))?;
    let fx = (x - source.origin_x) * source.width as f64 / source.logical_width;
    let fy = (y - source.origin_y) * source.height as f64 / source.logical_height;
    if !fx.is_finite()
        || !fy.is_finite()
        || fx < 0.0
        || fy < 0.0
        || fx >= source.width as f64
        || fy >= source.height as f64
    {
        return Ok(None);
    }
    Ok(Some(Point {
        x: (fx.round() as u32).min(source.width - 1),
        y: (fy.round() as u32).min(source.height - 1),
    }))
}

fn connect_bounded(path: &std::path::Path, timeout: Duration) -> io::Result<UnixStream> {
    use std::os::unix::ffi::OsStrExt;
    let bytes = path.as_os_str().as_bytes();
    if bytes.len() >= 108 {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "cursor socket path too long",
        ));
    }
    let fd = unsafe {
        libc::socket(
            libc::AF_UNIX,
            libc::SOCK_STREAM | libc::SOCK_CLOEXEC | libc::SOCK_NONBLOCK,
            0,
        )
    };
    if fd < 0 {
        return Err(io::Error::last_os_error());
    }
    let mut address: libc::sockaddr_un = unsafe { std::mem::zeroed() };
    address.sun_family = libc::AF_UNIX as libc::sa_family_t;
    for (slot, byte) in address.sun_path.iter_mut().zip(bytes.iter().copied()) {
        *slot = byte as libc::c_char;
    }
    let length = (std::mem::size_of_val(&address.sun_family) + bytes.len() + 1) as libc::socklen_t;
    let result =
        unsafe { libc::connect(fd, (&address as *const libc::sockaddr_un).cast(), length) };
    if result < 0
        && !matches!(
            io::Error::last_os_error().raw_os_error(),
            Some(libc::EINPROGRESS | libc::EAGAIN)
        )
    {
        let e = io::Error::last_os_error();
        unsafe {
            libc::close(fd);
        }
        return Err(e);
    }
    let mut pollfd = libc::pollfd {
        fd,
        events: libc::POLLOUT,
        revents: 0,
    };
    let millis = timeout.as_millis().min(i32::MAX as u128) as i32;
    if unsafe { libc::poll(&mut pollfd, 1, millis) } <= 0 {
        unsafe {
            libc::close(fd);
        }
        return Err(io::Error::new(
            io::ErrorKind::TimedOut,
            "cursor socket connect timeout",
        ));
    }
    let mut error = 0i32;
    let mut size = std::mem::size_of::<i32>() as libc::socklen_t;
    if unsafe {
        libc::getsockopt(
            fd,
            libc::SOL_SOCKET,
            libc::SO_ERROR,
            (&mut error as *mut i32).cast(),
            &mut size,
        )
    } != 0
        || error != 0
    {
        unsafe {
            libc::close(fd);
        }
        return Err(io::Error::from_raw_os_error(if error == 0 {
            libc::ECONNREFUSED
        } else {
            error
        }));
    }
    let flags = unsafe { libc::fcntl(fd, libc::F_GETFL) };
    if flags >= 0 {
        unsafe {
            libc::fcntl(fd, libc::F_SETFL, flags & !libc::O_NONBLOCK);
        }
    }
    Ok(unsafe { UnixStream::from_raw_fd(fd) })
}

pub struct Tracker {
    cache: Arc<Mutex<Option<(u64, Point)>>>,
    emitted: Mutex<u64>,
    stop: Arc<AtomicBool>,
    worker: Option<JoinHandle<()>>,
}
impl Tracker {
    pub fn start(config: &Value) -> Self {
        let cache = Arc::new(Mutex::new(None));
        let next = Arc::new(Mutex::new(0u64));
        let stop = Arc::new(AtomicBool::new(false));
        let thread_cache = Arc::clone(&cache);
        let thread_next = Arc::clone(&next);
        let thread_stop = Arc::clone(&stop);
        let source = source(config).ok();
        if let Some(source) = source {
            if let Ok(Some(point)) = read_once(source) {
                if let Ok(mut cache) = cache.lock() {
                    *cache = Some((1, point));
                }
                if let Ok(mut sequence) = next.lock() {
                    *sequence = 1;
                }
            }
        }
        let worker = std::thread::Builder::new()
            .name("omaremote-cursor".into())
            .spawn(move || {
                let Some(source) = source else {
                    return;
                };
                while !thread_stop.load(Ordering::Acquire) {
                    if let Ok(Some(point)) = read_once(source) {
                        if let Ok(mut seq) = thread_next.lock() {
                            if let Ok(mut cache) = thread_cache.lock() {
                                if cache.map(|(_, old)| old) != Some(point) {
                                    *seq = (*seq).wrapping_add(1);
                                    *cache = Some((*seq, point));
                                }
                            }
                        }
                    }
                    std::thread::sleep(Duration::from_millis(200));
                }
            })
            .ok();
        Self {
            cache,
            emitted: Mutex::new(0),
            stop,
            worker,
        }
    }
    pub fn initial(&self) -> Option<Point> {
        let sample = self.cache.lock().ok()?.to_owned()?;
        if let Ok(mut emitted) = self.emitted.lock() {
            *emitted = sample.0;
        }
        Some(sample.1)
    }
    pub fn pending(&self) -> Option<(u64, Point)> {
        let sample = self.cache.lock().ok()?.to_owned()?;
        let emitted = self.emitted.lock().ok()?;
        (sample.0 != *emitted).then_some(sample)
    }
    pub fn acknowledge(&self, sequence: u64) {
        if let Ok(mut emitted) = self.emitted.lock() {
            if sequence > *emitted {
                *emitted = sequence;
            }
        }
    }
}
impl Drop for Tracker {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Release);
        let _ = self.worker.take();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::net::UnixListener;
    use std::time::Instant;

    fn source() -> Source {
        Source {
            origin_x: 100.0,
            origin_y: 50.0,
            logical_width: 1000.0,
            logical_height: 1000.0,
            width: 750,
            height: 500,
        }
    }
    fn socket_path(label: &str) -> (std::path::PathBuf, std::path::PathBuf) {
        let root =
            std::env::temp_dir().join(format!("omaremote-cursor-{}-{}", std::process::id(), label));
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir(&root).unwrap();
        let path = root.join("cursor.sock");
        (root, path)
    }
    #[test]
    fn maps_logical_desktop_to_frame_and_omits_other_outputs() {
        let c = serde_json::json!({"width":750,"height":500,"cursor_source":{"origin_x":100,"origin_y":50,"logical_width":1000.0,"logical_height":1000.0}});
        assert_eq!(
            map_point(&c, 600.0, 550.0).unwrap(),
            Some(Point { x: 375, y: 250 })
        );
        assert_eq!(
            map_point(&c, 1099.999, 1049.999).unwrap(),
            Some(Point { x: 749, y: 499 })
        );
        assert_eq!(map_point(&c, 99.0, 550.0).unwrap(), None);
    }

    #[test]
    fn fragmented_reply_is_reassembled_and_mapped() {
        let (root, path) = socket_path("fragment");
        let listener = match UnixListener::bind(&path) {
            Ok(listener) => listener,
            Err(error) if error.kind() == io::ErrorKind::PermissionDenied => return,
            Err(error) => panic!("{error}"),
        };
        let worker = std::thread::spawn(move || {
            let (mut stream, _) = listener.accept().unwrap();
            let mut request = [0u8; 32];
            let _ = stream.read(&mut request);
            stream.write_all(br#"{"x":600,"#).unwrap();
            stream.write_all(br#""y":550}"#).unwrap();
        });
        let point = read_from_path(source(), &path).unwrap();
        worker.join().unwrap();
        let _ = std::fs::remove_dir_all(root);
        assert_eq!(point, Some(Point { x: 375, y: 250 }));
    }

    #[test]
    fn slow_reply_is_bounded() {
        let (root, path) = socket_path("slow");
        let listener = match UnixListener::bind(&path) {
            Ok(listener) => listener,
            Err(error) if error.kind() == io::ErrorKind::PermissionDenied => return,
            Err(error) => panic!("{error}"),
        };
        let worker = std::thread::spawn(move || {
            let (mut stream, _) = listener.accept().unwrap();
            let mut request = [0u8; 32];
            let _ = stream.read(&mut request);
            std::thread::sleep(Duration::from_millis(150));
            let _ = stream.write_all(br#"{"x":1,"y":1}"#);
        });
        let started = Instant::now();
        let result = read_from_path(source(), &path);
        let elapsed = started.elapsed();
        worker.join().unwrap();
        let _ = std::fs::remove_dir_all(root);
        assert!(result.is_err() && elapsed < Duration::from_millis(130));
    }

    #[test]
    fn symlink_socket_is_rejected() {
        let (root, path) = socket_path("symlink");
        let target = root.join("target");
        let listener = match UnixListener::bind(&target) {
            Ok(listener) => listener,
            Err(error) if error.kind() == io::ErrorKind::PermissionDenied => return,
            Err(error) => panic!("{error}"),
        };
        std::os::unix::fs::symlink(&target, &path).unwrap();
        assert!(read_from_path(source(), &path).is_err());
        drop(listener);
        let _ = std::fs::remove_dir_all(root);
    }
}
