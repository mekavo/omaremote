use std::io::{self, Read, Write};
use std::net::TcpStream;
use std::os::fd::{AsRawFd, FromRawFd};
use std::os::unix::{ffi::OsStrExt, net::UnixStream};
use std::path::Path;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

/// Linux pathname sockets connect synchronously or fail immediately with
/// EAGAIN when the listener backlog is full. Avoid waiting in the kernel
/// before callers can apply their read and write timeouts.
pub fn connect_local(path: &Path) -> io::Result<UnixStream> {
    let bytes = path.as_os_str().as_bytes();
    let mut address: libc::sockaddr_un = unsafe { std::mem::zeroed() };
    if bytes.is_empty() || bytes.len() >= address.sun_path.len() || bytes.contains(&0) {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "invalid local socket path",
        ));
    }
    address.sun_family = libc::AF_UNIX as libc::sa_family_t;
    for (slot, byte) in address.sun_path.iter_mut().zip(bytes.iter().copied()) {
        *slot = byte as libc::c_char;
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
    let stream = unsafe { UnixStream::from_raw_fd(fd) };
    let length =
        (std::mem::offset_of!(libc::sockaddr_un, sun_path) + bytes.len() + 1) as libc::socklen_t;
    if unsafe {
        libc::connect(
            stream.as_raw_fd(),
            (&address as *const libc::sockaddr_un).cast(),
            length,
        )
    } < 0
    {
        return Err(io::Error::last_os_error());
    }
    stream.set_nonblocking(false)?;
    Ok(stream)
}

fn socket_option(socket: &TcpStream, level: i32, option: i32, value: i32) -> io::Result<()> {
    // The descriptor remains borrowed for this synchronous call and value is
    // a correctly sized int. No process-wide network settings are changed.
    let result = unsafe {
        libc::setsockopt(
            socket.as_raw_fd(),
            level,
            option,
            (&value as *const i32).cast(),
            std::mem::size_of::<i32>() as libc::socklen_t,
        )
    };
    if result == 0 {
        Ok(())
    } else {
        Err(io::Error::last_os_error())
    }
}

pub fn configure_interactive(socket: &TcpStream) -> io::Result<()> {
    socket.set_nodelay(true)?;
    // A latest-frame mailbox alone cannot prevent stale video accumulating
    // in an automatically enlarged TCP send queue. Bound that queue as well.
    socket_option(socket, libc::SOL_SOCKET, libc::SO_SNDBUF, 64 * 1024)?;
    socket_option(
        socket,
        libc::IPPROTO_TCP,
        libc::TCP_NOTSENT_LOWAT,
        16 * 1024,
    )
}

/// Bounds workers before TLS or HTTP parsing. A failed spawn drops its permit.
pub struct WorkerLimit {
    active: Arc<AtomicUsize>,
    maximum: usize,
}
pub struct WorkerPermit(Arc<AtomicUsize>);
impl WorkerLimit {
    pub fn new(maximum: usize) -> Self {
        assert!(maximum > 0);
        Self {
            active: Arc::new(AtomicUsize::new(0)),
            maximum,
        }
    }
    pub fn acquire(&self) -> Option<WorkerPermit> {
        self.active
            .fetch_update(Ordering::AcqRel, Ordering::Acquire, |count| {
                (count < self.maximum).then_some(count + 1)
            })
            .ok()
            .map(|_| WorkerPermit(Arc::clone(&self.active)))
    }
}
impl Drop for WorkerPermit {
    fn drop(&mut self) {
        self.0.fetch_sub(1, Ordering::AcqRel);
    }
}

/// The deadline applies beneath rustls, including partial TLS handshake reads.
/// After a complete bounded HTTP request, ordinary stream idle timeouts apply.
pub struct RequestBudget {
    pending: Arc<AtomicBool>,
    deadline: Arc<Mutex<Instant>>,
}
impl RequestBudget {
    pub fn new(total: Duration) -> Self {
        Self {
            pending: Arc::new(AtomicBool::new(true)),
            deadline: Arc::new(Mutex::new(Instant::now() + total)),
        }
    }
    pub fn complete(&self) {
        self.pending.store(false, Ordering::Release);
    }
    pub fn restart(&self, total: Duration) -> io::Result<()> {
        *self
            .deadline
            .lock()
            .map_err(|_| io::Error::other("request deadline unavailable"))? =
            Instant::now() + total;
        self.pending.store(true, Ordering::Release);
        Ok(())
    }
    pub fn wrap(&self, socket: TcpStream) -> RequestSocket {
        RequestSocket {
            socket,
            pending: Arc::clone(&self.pending),
            deadline: Arc::clone(&self.deadline),
        }
    }
}
pub struct RequestSocket {
    socket: TcpStream,
    pending: Arc<AtomicBool>,
    deadline: Arc<Mutex<Instant>>,
}
impl RequestSocket {
    fn timeout(&self) -> io::Result<Duration> {
        let idle = Duration::from_secs(5);
        if !self.pending.load(Ordering::Acquire) {
            return Ok(idle);
        }
        self.deadline
            .lock()
            .map_err(|_| io::Error::other("request deadline unavailable"))?
            .checked_duration_since(Instant::now())
            .filter(|remaining| !remaining.is_zero())
            .map(|remaining| remaining.min(idle))
            .ok_or_else(|| {
                io::Error::new(
                    io::ErrorKind::TimedOut,
                    "TLS/HTTP request deadline exceeded",
                )
            })
    }
}
impl Read for RequestSocket {
    fn read(&mut self, buffer: &mut [u8]) -> io::Result<usize> {
        self.socket.set_read_timeout(Some(self.timeout()?))?;
        self.socket.read(buffer)
    }
}
impl Write for RequestSocket {
    fn write(&mut self, buffer: &[u8]) -> io::Result<usize> {
        self.socket.set_write_timeout(Some(self.timeout()?))?;
        self.socket.write(buffer)
    }
    fn flush(&mut self) -> io::Result<()> {
        self.socket.flush()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::TcpListener;
    use std::thread;

    #[test]
    fn stalled_receiver_backpressures_interactive_sender() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let mut sender = TcpStream::connect(listener.local_addr().unwrap()).unwrap();
        let (receiver, _) = listener.accept().unwrap();
        socket_option(&receiver, libc::SOL_SOCKET, libc::SO_RCVBUF, 16 * 1024).unwrap();
        configure_interactive(&sender).unwrap();
        assert!(sender.nodelay().unwrap());
        sender
            .set_write_timeout(Some(Duration::from_millis(100)))
            .unwrap();
        let payload = vec![0; 1024 * 1024];
        let started = Instant::now();
        let mut written = 0;
        while written < payload.len() {
            match sender.write(&payload[written..]) {
                Ok(0) => panic!("unexpected closed sender"),
                Ok(count) => written += count,
                Err(error) => {
                    assert!(matches!(
                        error.kind(),
                        io::ErrorKind::WouldBlock | io::ErrorKind::TimedOut
                    ));
                    break;
                }
            }
        }
        assert!(
            written < payload.len(),
            "stalled receiver accepted an entire megabyte of stale video"
        );
        assert!(started.elapsed() < Duration::from_secs(3));
    }

    #[test]
    fn worker_admission_releases_slots_on_drop() {
        let limit = WorkerLimit::new(2);
        let first = limit.acquire().unwrap();
        let second = limit.acquire().unwrap();
        assert!(limit.acquire().is_none());
        drop(first);
        assert!(limit.acquire().is_some());
        drop(second);
        assert_eq!(limit.active.load(Ordering::Acquire), 0);
    }

    #[test]
    fn continuous_partial_reads_cannot_extend_request_deadline() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let mut client = TcpStream::connect(listener.local_addr().unwrap()).unwrap();
        let (socket, _) = listener.accept().unwrap();
        let budget = RequestBudget::new(Duration::from_millis(300));
        let mut server = budget.wrap(socket);
        let drip = thread::spawn(move || {
            for _ in 0..20 {
                if client.write_all(b"x").is_err() {
                    break;
                }
                thread::sleep(Duration::from_millis(40));
            }
        });
        let started = Instant::now();
        let mut count = 0;
        loop {
            match server.read(&mut [0; 1]) {
                Ok(1) => count += 1,
                Err(error) => {
                    assert!(matches!(
                        error.kind(),
                        io::ErrorKind::TimedOut | io::ErrorKind::WouldBlock
                    ));
                    break;
                }
                other => panic!("Unexpected drip result: {other:?}"),
            }
        }
        assert!(count > 1);
        assert!(started.elapsed() < Duration::from_secs(2));
        drop(server);
        drip.join().unwrap();
    }

    #[test]
    fn completed_request_allows_stream_beyond_initial_deadline() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let mut client = TcpStream::connect(listener.local_addr().unwrap()).unwrap();
        let (socket, _) = listener.accept().unwrap();
        let budget = RequestBudget::new(Duration::from_millis(10));
        let mut server = budget.wrap(socket);
        budget.complete();
        thread::sleep(Duration::from_millis(30));
        client.write_all(b"x").unwrap();
        let mut byte = [0];
        server.read_exact(&mut byte).unwrap();
        assert_eq!(&byte, b"x");
    }
}
