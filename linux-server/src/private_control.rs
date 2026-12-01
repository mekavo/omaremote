//! Experimental lab-only compositor control. Public private-console capability
//! remains disabled. Network authorization is enforced by the session handler.
use std::io::{self, Read};
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd};
use std::os::unix::fs::{MetadataExt, OpenOptionsExt};
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::time::{Duration, Instant};

fn failure() -> io::Error {
    io::Error::other("private desktop control unavailable")
}
fn clipboard_chunk(
    data: &[u8],
    offset: usize,
    expected: Option<usize>,
) -> io::Result<(usize, &[u8])> {
    if !(4..=1028).contains(&data.len()) {
        return Err(failure());
    }
    let total = u32::from_le_bytes(data[..4].try_into().unwrap()) as usize;
    let count = data.len() - 4;
    let end = offset.checked_add(count).ok_or_else(failure)?;
    if total > 65536
        || expected.is_some_and(|length| length != total)
        || end > total
        || count == 0 && offset < total
    {
        return Err(failure());
    }
    Ok((total, &data[4..]))
}
fn text_chunks(text: &str) -> io::Result<Vec<&str>> {
    if text.is_empty()
        || text.len() > 4096
        || text
            .chars()
            .any(|c| c.is_control() && !matches!(c, '\n' | '\r' | '\t'))
    {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "invalid private text input",
        ));
    }
    let mut chunks = Vec::new();
    let mut start = 0;
    for (count, (offset, _)) in text.char_indices().enumerate() {
        if count > 0 && count % 128 == 0 {
            chunks.push(&text[start..offset]);
            start = offset;
        }
    }
    chunks.push(&text[start..]);
    Ok(chunks)
}
pub fn enabled() -> bool {
    std::env::args().any(|a| a == "--private-console-lab")
}
pub fn validate_lab(bind: &str) -> io::Result<()> {
    if enabled()
        && (std::env::var("OMAREMOTE_PRIVATE_LAB").as_deref() != Ok("1")
            || std::env::var("XDG_RUNTIME_DIR").as_deref() != Ok("/tmp/r")
            || Path::new("/dev/input").exists()
            || !bind
                .parse::<std::net::SocketAddr>()
                .is_ok_and(|a| a.ip().is_loopback()))
    {
        return Err(failure());
    }
    Ok(())
}
fn context() -> io::Result<(PathBuf, libc::pid_t)> {
    let args: Vec<_> = std::env::args().collect();
    let path = PathBuf::from(
        args.windows(2)
            .find(|p| p[0] == "--private-context-helper")
            .ok_or_else(failure)?[1]
            .clone(),
    );
    crate::state_paths::validate_parent_chain(&path)?;
    let file = std::fs::OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK | libc::O_NOCTTY)
        .open(&path)?;
    crate::state_paths::validate_public_file(&file, "untrusted private context helper")?;
    let mut child = Command::new("timeout")
        .args(["--kill-after=1s", "5s", "/usr/bin/python3", "-I"])
        .arg(path)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()?;
    let mut bytes = Vec::new();
    child
        .stdout
        .take()
        .ok_or_else(failure)?
        .take(2049)
        .read_to_end(&mut bytes)?;
    if !child.wait()?.success() || bytes.len() > 2048 {
        return Err(failure());
    }
    let data: serde_json::Value = serde_json::from_slice(&bytes).map_err(|_| failure())?;
    if data.as_object().is_none_or(|o| o.len() != 3)
        || data["uid"].as_u64() != Some(crate::state_paths::current_uid()? as u64)
    {
        return Err(failure());
    }
    let pid = data["pid"]
        .as_i64()
        .filter(|p| *p > 1 && *p <= i32::MAX as i64)
        .ok_or_else(failure)? as libc::pid_t;
    let socket = PathBuf::from(data["socket"].as_str().ok_or_else(failure)?);
    if !socket.starts_with("/tmp/r/hypr")
        || socket.file_name().and_then(|s| s.to_str()) != Some(".omaremote-private.sock")
    {
        return Err(failure());
    }
    crate::state_paths::validate_parent_chain(&socket)?;
    let info = std::fs::symlink_metadata(&socket)?;
    use std::os::unix::fs::FileTypeExt;
    if !info.file_type().is_socket()
        || info.uid() != crate::state_paths::current_uid()?
        || info.mode() & 0o777 != 0o600
    {
        return Err(failure());
    }
    Ok((socket, pid))
}
fn poll(fd: i32, events: i16, deadline: Instant) -> io::Result<i16> {
    loop {
        let now = Instant::now();
        if now >= deadline {
            return Err(failure());
        }
        let mut item = libc::pollfd {
            fd,
            events,
            revents: 0,
        };
        let timeout = (deadline - now).as_millis().clamp(1, 2000) as i32;
        // The pointer refers to one initialized pollfd for the call duration.
        let result = unsafe { libc::poll(&mut item, 1, timeout) };
        if result > 0 {
            return Ok(item.revents);
        }
        if result == 0 {
            return Err(failure());
        }
        if io::Error::last_os_error().kind() != io::ErrorKind::Interrupted {
            return Err(failure());
        }
    }
}
pub struct Control {
    socket: OwnedFd,
    peer: OwnedFd,
    epoch: u64,
    sequence: u64,
    lease: [u8; 48],
    last_pointer: Option<(u32, u32)>,
    pending_lease: Option<[u8; 48]>,
}
impl Control {
    pub fn connect(output: &crate::display::Output, lease: &str) -> io::Result<Self> {
        if !enabled()
            || lease.len() != 48
            || !lease
                .bytes()
                .all(|c| c.is_ascii_digit() || (b'a'..=b'f').contains(&c))
        {
            return Err(failure());
        }
        let (path, pid) = context()?;
        let bytes = path.as_os_str().as_encoded_bytes();
        // Zero-initialized sockaddr_un, filled with a bounded pathname below.
        let mut address: libc::sockaddr_un = unsafe { std::mem::zeroed() };
        if bytes.len() >= address.sun_path.len() {
            return Err(failure());
        }
        address.sun_family = libc::AF_UNIX as libc::sa_family_t;
        for (a, b) in address.sun_path.iter_mut().zip(bytes) {
            *a = *b as libc::c_char;
        }
        let raw = unsafe {
            libc::socket(
                libc::AF_UNIX,
                libc::SOCK_SEQPACKET | libc::SOCK_NONBLOCK | libc::SOCK_CLOEXEC,
                0,
            )
        };
        if raw < 0 {
            return Err(failure());
        }
        // socket() returned sole ownership of a valid descriptor.
        let socket = unsafe { OwnedFd::from_raw_fd(raw) };
        let length =
            (std::mem::size_of::<libc::sa_family_t>() + bytes.len() + 1) as libc::socklen_t;
        if unsafe { libc::connect(raw, (&address as *const libc::sockaddr_un).cast(), length) } != 0
        {
            return Err(failure());
        }
        let mut identity: libc::ucred = unsafe { std::mem::zeroed() };
        let mut size = std::mem::size_of_val(&identity) as libc::socklen_t;
        if unsafe {
            libc::getsockopt(
                raw,
                libc::SOL_SOCKET,
                libc::SO_PEERCRED,
                (&mut identity as *mut libc::ucred).cast(),
                &mut size,
            )
        } != 0
            || size as usize != std::mem::size_of_val(&identity)
            || identity.pid != pid
            || identity.uid != crate::state_paths::current_uid()?
        {
            return Err(failure());
        }
        let mut peer = -1;
        size = std::mem::size_of::<i32>() as libc::socklen_t;
        if unsafe {
            libc::getsockopt(
                raw,
                libc::SOL_SOCKET,
                libc::SO_PEERPIDFD,
                (&mut peer as *mut i32).cast(),
                &mut size,
            )
        } != 0
            || peer < 0
        {
            return Err(failure());
        }
        let peer = unsafe { OwnedFd::from_raw_fd(peer) };
        let mut control = Self {
            socket,
            peer,
            epoch: 0,
            sequence: 0,
            lease: lease.as_bytes().try_into().map_err(|_| failure())?,
            last_pointer: None,
            pending_lease: None,
        };
        if control.read(0, 0)? != (100, 0) {
            return Err(failure());
        }
        if control.request(1, output.name.as_bytes())? != 200 {
            return Err(failure());
        }
        control.wait_ready()?;
        Ok(control)
    }
    fn wait_ready(&mut self) -> io::Result<()> {
        let deadline = Instant::now() + Duration::from_secs(3);
        loop {
            match self.request(5, &[])? {
                204 => return Ok(()),
                425 if Instant::now() < deadline => std::thread::sleep(Duration::from_millis(25)),
                _ => return Err(failure()),
            }
        }
    }
    pub fn healthy(&self) -> bool {
        for (fd, events) in [
            (self.peer.as_raw_fd(), libc::POLLIN),
            (self.socket.as_raw_fd(), libc::POLLHUP | libc::POLLERR),
        ] {
            let mut item = libc::pollfd {
                fd,
                events,
                revents: 0,
            };
            if unsafe { libc::poll(&mut item, 1, 0) } < 0 || item.revents != 0 {
                return false;
            }
        }
        true
    }
    fn read(&self, op: u8, sequence: u64) -> io::Result<(u16, u64)> {
        let (status, epoch, payload) = self.read_data(op, sequence)?;
        if !payload.is_empty() {
            return Err(failure());
        }
        Ok((status, epoch))
    }
    fn read_data(&self, op: u8, sequence: u64) -> io::Result<(u16, u64, Vec<u8>)> {
        let deadline = Instant::now() + Duration::from_secs(2);
        let _ = poll(self.socket.as_raw_fd(), libc::POLLIN, deadline)?;
        let mut bytes = [0u8; 1053];
        let mut io = libc::iovec {
            iov_base: bytes.as_mut_ptr().cast(),
            iov_len: bytes.len(),
        };
        let mut msg: libc::msghdr = unsafe { std::mem::zeroed() };
        msg.msg_iov = &mut io;
        msg.msg_iovlen = 1;
        // No ancillary buffer: the kernel disposes any passed descriptors, and
        // MSG_CTRUNC makes unexpected ancillary data a protocol failure.
        let size = unsafe {
            libc::recvmsg(
                self.socket.as_raw_fd(),
                &mut msg,
                libc::MSG_DONTWAIT | libc::MSG_TRUNC,
            )
        };
        if !(24..=1052).contains(&size)
            || msg.msg_flags & (libc::MSG_TRUNC | libc::MSG_CTRUNC) != 0
            || &bytes[..4] != b"OMPR"
            || bytes[4] != 1
            || bytes[5] != op
            || u64::from_le_bytes(bytes[16..24].try_into().unwrap()) != sequence
        {
            return Err(failure());
        }
        let status = u16::from_le_bytes(bytes[6..8].try_into().unwrap());
        if (op != 10 || status != 200) && size != 24 || op == 10 && status == 200 && size < 28 {
            return Err(failure());
        }
        Ok((
            status,
            u64::from_le_bytes(bytes[8..16].try_into().unwrap()),
            bytes[24..size as usize].to_vec(),
        ))
    }
    fn request(&mut self, op: u8, body: &[u8]) -> io::Result<u16> {
        let (status, payload) = self.request_data(op, body)?;
        if !payload.is_empty() {
            return Err(failure());
        }
        Ok(status)
    }
    fn request_data(&mut self, op: u8, body: &[u8]) -> io::Result<(u16, Vec<u8>)> {
        if !self.healthy() {
            return Err(failure());
        }
        self.sequence = self.sequence.checked_add(1).ok_or_else(failure)?;
        let mut packet = Vec::with_capacity(72 + body.len());
        packet.extend_from_slice(b"OMPC");
        packet.extend_from_slice(&[1, op, 0, 0]);
        packet.extend_from_slice(&self.epoch.to_le_bytes());
        packet.extend_from_slice(&self.sequence.to_le_bytes());
        packet.extend_from_slice(&self.lease);
        packet.extend_from_slice(body);
        if packet.len()
            > match op {
                8 => 584,
                12 => 1096,
                _ => 256,
            }
        {
            return Err(failure());
        }
        let _ = poll(
            self.socket.as_raw_fd(),
            libc::POLLOUT,
            Instant::now() + Duration::from_secs(2),
        )?;
        if unsafe {
            libc::send(
                self.socket.as_raw_fd(),
                packet.as_ptr().cast(),
                packet.len(),
                libc::MSG_DONTWAIT | libc::MSG_NOSIGNAL,
            )
        } != packet.len() as isize
        {
            return Err(failure());
        }
        let (status, epoch, payload) = self.read_data(op, self.sequence)?;
        if op == 1 && status == 200 {
            if epoch == 0 {
                return Err(failure());
            }
            self.epoch = epoch;
        } else if op == 15 && status == 204 {
            if self.pending_lease.is_none() || self.epoch.checked_add(1) != Some(epoch) {
                return Err(failure());
            }
            self.epoch = epoch;
        } else if epoch != self.epoch {
            return Err(failure());
        }
        Ok((status, payload))
    }
    pub fn heartbeat(&mut self) -> io::Result<()> {
        if self.request(2, &[])? == 204 {
            Ok(())
        } else {
            Err(failure())
        }
    }
    pub fn prepare_resize(
        &mut self,
        layout: crate::display::Layout,
        lease: &str,
    ) -> io::Result<()> {
        if self.pending_lease.is_some()
            || lease.len() != 48
            || !lease
                .bytes()
                .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
            || lease.as_bytes() == self.lease
        {
            return Err(failure());
        }
        self.heartbeat()?;
        let mut body = Vec::with_capacity(60);
        body.extend_from_slice(lease.as_bytes());
        for value in [layout.width, layout.height, layout.scale] {
            body.extend_from_slice(&value.to_le_bytes());
        }
        if self.request(14, &body)? != 204 {
            return Err(failure());
        }
        self.pending_lease = Some(lease.as_bytes().try_into().map_err(|_| failure())?);
        self.wait_ready()
    }
    pub fn commit_resize(&mut self) -> io::Result<()> {
        if self.pending_lease.is_none() || self.request(15, &[])? != 204 {
            return Err(failure());
        }
        self.lease = self.pending_lease.take().ok_or_else(failure)?;
        self.last_pointer = None;
        self.heartbeat()
    }
    pub fn pointer(&mut self, x: u32, y: u32, buttons: u8) -> io::Result<()> {
        let mut body = Vec::with_capacity(9);
        body.extend_from_slice(&x.to_le_bytes());
        body.extend_from_slice(&y.to_le_bytes());
        body.push(buttons);
        if self.request(4, &body)? == 204 {
            self.last_pointer = Some((x, y));
            Ok(())
        } else {
            Err(failure())
        }
    }
    pub fn release_buttons(&mut self) -> io::Result<()> {
        if let Some((x, y)) = self.last_pointer {
            self.pointer(x, y, 0)
        } else {
            Ok(())
        }
    }
    pub fn scroll(&mut self, steps: i32) -> io::Result<()> {
        if steps == 0 || !(-120..=120).contains(&steps) {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "invalid private scroll amount",
            ));
        }
        if self.request(6, &steps.to_le_bytes())? == 204 {
            Ok(())
        } else {
            Err(failure())
        }
    }
    pub fn chord(&mut self, value: &str) -> io::Result<()> {
        let (key, mask) = crate::keyboard::private_chord(value).map_err(|_| {
            io::Error::new(
                io::ErrorKind::InvalidInput,
                "invalid private keyboard chord",
            )
        })?;
        let mut body = Vec::with_capacity(3);
        body.extend_from_slice(&key.to_le_bytes());
        body.push(mask);
        if self.request(7, &body)? == 204 {
            Ok(())
        } else {
            Err(failure())
        }
    }
    pub fn text(&mut self, value: &str) -> io::Result<()> {
        // Validate the entire commit before sending its first chunk. Never
        // retry uncertain text input or put it into argv/logs/clipboard.
        for chunk in text_chunks(value)? {
            if self.request(8, chunk.as_bytes())? != 204 {
                return Err(failure());
            }
        }
        Ok(())
    }
    fn clipboard_status(status: u16) -> io::Error {
        let kind = match status {
            400 => io::ErrorKind::InvalidInput,
            413 => io::ErrorKind::FileTooLarge,
            408 => io::ErrorKind::TimedOut,
            415 => io::ErrorKind::Unsupported,
            409 | 503 => io::ErrorKind::WouldBlock,
            _ => io::ErrorKind::Other,
        };
        io::Error::new(kind, "private clipboard unavailable")
    }
    pub fn clipboard_set(&mut self, text: &str) -> io::Result<()> {
        if text.len() > 65536 {
            return Err(Self::clipboard_status(413));
        }
        if text.contains('\0') {
            return Err(Self::clipboard_status(400));
        }
        let status = self.request(11, &(text.len() as u32).to_le_bytes())?;
        if status != 204 {
            return Err(Self::clipboard_status(status));
        }
        for chunk in text.as_bytes().chunks(1024) {
            let status = self.request(12, chunk)?;
            if status != 204 {
                return Err(Self::clipboard_status(status));
            }
        }
        let status = self.request(13, &[])?;
        if status == 204 {
            Ok(())
        } else {
            Err(Self::clipboard_status(status))
        }
    }
    pub fn clipboard_start_read(&mut self) -> io::Result<()> {
        let status = self.request(9, &[])?;
        if status == 202 {
            Ok(())
        } else {
            Err(Self::clipboard_status(status))
        }
    }
    pub fn clipboard_poll_read(
        &mut self,
        offset: usize,
        expected: Option<usize>,
    ) -> io::Result<Option<(usize, Vec<u8>)>> {
        let (status, data) = self.request_data(10, &(offset as u32).to_le_bytes())?;
        if status == 425 {
            return Ok(None);
        }
        if status != 200 {
            return Err(Self::clipboard_status(status));
        }
        let (total, chunk) = clipboard_chunk(&data, offset, expected)?;
        Ok(Some((total, chunk.to_vec())))
    }
}

#[cfg(test)]
mod text_tests {
    use super::*;
    #[test]
    fn clipboard_chunks_are_bounded_and_cannot_change_total_or_stall() {
        let valid = [4, 0, 0, 0, b'a', b'b'];
        assert_eq!(
            clipboard_chunk(&valid, 0, None).unwrap(),
            (4, b"ab".as_slice())
        );
        assert_eq!(
            clipboard_chunk(&[0, 0, 0, 0], 0, None).unwrap(),
            (0, b"".as_slice())
        );
        for (data, offset, expected) in [
            (vec![], 0, None),
            (vec![1, 0, 1, 0], 0, None),
            (vec![8, 0, 0, 0], 0, None),
            (valid.to_vec(), 3, None),
            (valid.to_vec(), 0, Some(5)),
            (valid.to_vec(), usize::MAX, None),
            (vec![0; 1029], 0, None),
        ] {
            assert!(clipboard_chunk(&data, offset, expected).is_err());
        }
    }
    #[test]
    fn unicode_chunking_preserves_scalars_and_exact_commit() {
        let value = "café Ω 中文 😀 e\u{301} 👩\u{200d}💻".repeat(30);
        let chunks = text_chunks(&value).unwrap();
        assert!(chunks
            .iter()
            .all(|c| c.chars().count() <= 128 && c.len() <= 512));
        assert_eq!(chunks.concat(), value);
        assert_eq!(text_chunks(&"a".repeat(4096)).unwrap().len(), 32);
    }
    #[test]
    fn invalid_commit_is_rejected_before_any_chunk_is_available() {
        for value in [
            String::new(),
            "x".repeat(4097),
            "valid prefix\0bad".into(),
            "prefix\u{1b}bad".into(),
            "prefix\u{85}bad".into(),
        ] {
            assert_eq!(
                text_chunks(&value).unwrap_err().kind(),
                io::ErrorKind::InvalidInput
            );
        }
        assert_eq!(
            text_chunks("line\n\tend\r").unwrap().concat(),
            "line\n\tend\r"
        );
    }
}
