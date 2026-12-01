//! Persist the exact login session before exposing its desktop. No credentials
//! belong in this marker. A service exit hook can recover after process death.
use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Write};
use std::os::unix::fs::OpenOptionsExt;
use std::path::{Path, PathBuf};
use std::process::Command;
use std::time::{Duration, Instant};

use crate::keyboard;
use crate::mouse;
use crate::state_paths;

const NOFOLLOW: i32 = 0x20000;
const SESSION_PROPERTIES: [&str; 6] = [
    "--property=User",
    "--property=Type",
    "--property=Class",
    "--property=Active",
    "--property=Remote",
    "--property=TimestampMonotonic",
];

#[derive(Debug, PartialEq, Eq)]
struct Identity {
    session: String,
    uid: String,
    timestamp: String,
    boot: String,
}

#[derive(Debug, PartialEq, Eq)]
struct Marker {
    identity: Identity,
    lock_on_disconnect: bool,
    policy_valid: bool,
}

fn failure(message: &str) -> io::Error {
    io::Error::other(message)
}

fn release_input() -> io::Result<()> {
    let pointer = mouse::release_all();
    let modifiers = keyboard::release_modifiers();
    pointer.and(modifiers)
}

fn owner_uid() -> io::Result<String> {
    fs::read_to_string("/proc/self/status")?
        .lines()
        .find_map(|line| {
            line.strip_prefix("Uid:")?
                .split_whitespace()
                .next()
                .map(str::to_owned)
        })
        .ok_or_else(|| failure("cannot determine host UID"))
}

fn query(args: &[&str]) -> io::Result<String> {
    let result = Command::new("timeout")
        .args(["--kill-after=1s", "2s", "loginctl"])
        .args(args)
        .output()?;
    if !result.status.success() {
        return Err(failure("login session query failed"));
    }
    String::from_utf8(result.stdout).map_err(|_| failure("invalid session query response"))
}

fn inspect(id: &str, active: bool) -> io::Result<Identity> {
    if id.is_empty() || id.len() > 128 || !id.chars().all(|c| c.is_ascii_alphanumeric() || c == '-')
    {
        return Err(failure("invalid login session ID"));
    }
    let mut args = vec!["show-session", id];
    args.extend(SESSION_PROPERTIES);
    let response = query(&args)?;
    let properties: std::collections::HashMap<_, _> = response
        .lines()
        .filter_map(|line| line.split_once('='))
        .collect();
    let uid = owner_uid()?;
    if properties.get("User").copied() != Some(uid.as_str())
        || properties.get("Type").copied() != Some("wayland")
        || properties.get("Class").copied() != Some("user")
        || properties.get("Remote").copied() != Some("no")
        || (active && properties.get("Active").copied() != Some("yes"))
    {
        return Err(failure("login session identity mismatch"));
    }
    let timestamp = properties
        .get("TimestampMonotonic")
        .filter(|v| !v.is_empty() && v.bytes().all(|b| b.is_ascii_digit()))
        .ok_or_else(|| failure("missing login session timestamp"))?
        .to_string();
    Ok(Identity {
        session: id.to_owned(),
        uid,
        timestamp,
        boot: fs::read_to_string("/proc/sys/kernel/random/boot_id")?
            .trim()
            .to_owned(),
    })
}

fn select() -> io::Result<Identity> {
    let sessions = query(&["list-sessions", "--no-legend", "--no-pager"])?;
    let candidates: Vec<_> = sessions
        .lines()
        .filter_map(|line| line.split_whitespace().next())
        .filter_map(|id| inspect(id, true).ok())
        .collect();
    if candidates.len() != 1 {
        return Err(failure(
            "exactly one active local Wayland session is required",
        ));
    }
    let candidate = candidates.into_iter().next().unwrap();
    if inspect(&candidate.session, true)? != candidate {
        return Err(failure("active login session changed during selection"));
    }
    Ok(candidate)
}

/// Validate that exactly one active local Wayland session is selectable.
/// This performs no marker, lock, input, or desktop mutation.
pub fn check_active() -> io::Result<()> {
    select().map(|_| ())
}

fn policy_guard(path: &Path) -> PathBuf {
    path.with_extension("policy-pending")
}

fn policy_update_pending(path: &Path) -> io::Result<bool> {
    match fs::symlink_metadata(policy_guard(path)) {
        Ok(_) => Ok(true),
        Err(error) if error.kind() == io::ErrorKind::NotFound => Ok(false),
        Err(error) => Err(error),
    }
}

fn read(path: &Path) -> io::Result<Option<Marker>> {
    state_paths::validate_parent_chain(path)?;
    let file = match OpenOptions::new()
        .read(true)
        .custom_flags(NOFOLLOW | libc::O_NONBLOCK)
        .open(path)
    {
        Ok(file) => file,
        Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(None),
        Err(error) => return Err(error),
    };
    state_paths::validate_parent_chain(path)?;
    state_paths::validate_private_file(&file, false, "invalid active-session marker")?;
    let mut bytes = Vec::new();
    file.take(4097).read_to_end(&mut bytes)?;
    if bytes.len() > 4096 {
        return Err(failure("active-session marker too large"));
    }
    let value: serde_json::Value =
        serde_json::from_slice(&bytes).map_err(|_| failure("invalid active-session marker"))?;
    let field = |name: &str| {
        value[name]
            .as_str()
            .map(str::to_owned)
            .ok_or_else(|| failure("invalid active-session marker"))
    };
    let identity = Identity {
        session: field("session")?,
        uid: field("uid")?,
        timestamp: field("timestamp")?,
        boot: field("boot")?,
    };
    // Old markers predate the preference and retain the secure default. A
    // present non-boolean value is also fail-closed: it must never suppress a
    // native lock during recovery.
    let (lock_on_disconnect, policy_valid) = match value.get("lock_on_disconnect") {
        None => (true, true),
        Some(value) => (value.as_bool().unwrap_or(true), value.as_bool().is_some()),
    };
    Ok(Some(Marker {
        identity,
        lock_on_disconnect: lock_on_disconnect || policy_update_pending(path)?,
        policy_valid,
    }))
}

pub fn acquire(directory: &Path) -> io::Result<File> {
    state_paths::ensure_state_directory(directory)?;
    let file = OpenOptions::new()
        .read(true)
        .write(true)
        .create(true)
        .truncate(false)
        .mode(0o600)
        .custom_flags(NOFOLLOW)
        .open(directory.join("host.lock"))?;
    state_paths::validate_private_file(&file, true, "invalid host lock")?;
    file.try_lock()
        .map_err(|_| failure("another host or recovery process is running"))?;
    Ok(file)
}

pub fn mark(path: &Path) -> io::Result<()> {
    mark_with_policy(path, true)
}

pub fn mark_with_policy(path: &Path, lock_on_disconnect: bool) -> io::Result<()> {
    state_paths::ensure_state_directory(
        path.parent()
            .ok_or_else(|| failure("missing marker directory"))?,
    )?;
    if let Some(previous) = read(path)? {
        if !previous.policy_valid {
            return Err(failure("invalid active-session lock policy"));
        }
        if previous.lock_on_disconnect != lock_on_disconnect {
            return replace_policy(path, lock_on_disconnect);
        }
        if select()? != previous.identity {
            return Err(failure("active desktop changed; admission refused"));
        }
        return Ok(());
    }
    let identity = select()?;
    let bytes=serde_json::json!({"session":identity.session,"uid":identity.uid,"timestamp":identity.timestamp,"boot":identity.boot,"lock_on_disconnect":lock_on_disconnect}).to_string();
    publish_new_marker(path, |file| {
        file.write_all(bytes.as_bytes())?;
        file.sync_all()
    })
}

// A failed write must not publish an empty/partial recovery marker. Complete
// and sync the private staging file before a no-replace atomic publication.
fn publish_new_marker(
    path: &Path,
    write: impl FnOnce(&mut File) -> io::Result<()>,
) -> io::Result<()> {
    use std::ffi::CString;
    use std::os::unix::ffi::OsStrExt;
    let parent = path
        .parent()
        .ok_or_else(|| failure("missing marker directory"))?;
    let mut nonce = [0u8; 16];
    File::open("/dev/urandom")?.read_exact(&mut nonce)?;
    let suffix: String = nonce.iter().map(|byte| format!("{byte:02x}")).collect();
    let temporary = parent.join(format!(".active-session.{suffix}.new"));
    let mut file = OpenOptions::new()
        .write(true)
        .create_new(true)
        .mode(0o600)
        .custom_flags(NOFOLLOW)
        .open(&temporary)?;
    let result = (|| {
        write(&mut file)?;
        let from = CString::new(temporary.as_os_str().as_bytes())
            .map_err(|_| failure("invalid marker staging path"))?;
        let to = CString::new(path.as_os_str().as_bytes())
            .map_err(|_| failure("invalid marker path"))?;
        // Both NUL-terminated paths live through this Linux syscall. NOREPLACE
        // preserves a marker created by another writer after our initial read.
        let renamed = unsafe {
            libc::renameat2(
                libc::AT_FDCWD,
                from.as_ptr(),
                libc::AT_FDCWD,
                to.as_ptr(),
                libc::RENAME_NOREPLACE,
            )
        };
        if renamed != 0 {
            return Err(io::Error::last_os_error());
        }
        File::open(parent)?.sync_all()
    })();
    if result.is_err() {
        let _ = fs::remove_file(&temporary);
    }
    result
}

fn replace_policy(path: &Path, lock_on_disconnect: bool) -> io::Result<()> {
    let previous = read(path)?.ok_or_else(|| failure("active-session marker missing"))?;
    if !previous.policy_valid {
        return Err(failure("invalid active-session lock policy"));
    }
    if select()? != previous.identity {
        return Err(failure("active desktop changed; policy update refused"));
    }
    if inspect(&previous.identity.session, false)? != previous.identity {
        return Err(failure("active-session identity changed"));
    }
    let parent = path
        .parent()
        .ok_or_else(|| failure("missing marker directory"))?;
    let directory = File::open(parent)?;
    let guard = policy_guard(path);
    // Persist a conservative recovery policy before publishing a replacement.
    // A failed rename or sync leaves the guard in place until recovery.
    OpenOptions::new()
        .write(true)
        .create_new(true)
        .mode(0o600)
        .open(&guard)?
        .sync_all()?;
    directory.sync_all()?;
    write_policy_marker(path, &previous.identity, lock_on_disconnect, &directory)?;
    fs::remove_file(&guard)?;
    if let Err(error) = directory.sync_all() {
        eprintln!("lock policy guard removal was not synced; crash recovery may lock: {error}");
    }
    Ok(())
}

fn write_policy_marker(
    path: &Path,
    identity: &Identity,
    lock_on_disconnect: bool,
    directory: &File,
) -> io::Result<()> {
    let temporary = path.with_extension(format!("{}.tmp", std::process::id()));
    let result = (|| {
        let mut file = OpenOptions::new()
            .write(true)
            .create_new(true)
            .mode(0o600)
            .custom_flags(NOFOLLOW)
            .open(&temporary)?;
        file.write_all(
            serde_json::json!({
                "session": identity.session,
                "uid": identity.uid,
                "timestamp": identity.timestamp,
                "boot": identity.boot,
                "lock_on_disconnect": lock_on_disconnect,
            })
            .to_string()
            .as_bytes(),
        )?;
        file.sync_all()?;
        fs::rename(&temporary, path)?;
        directory.sync_all()
    })();
    if result.is_err() {
        let _ = fs::remove_file(&temporary);
    }
    result
}

pub fn disconnect_lock_policy(path: &Path) -> io::Result<bool> {
    match read(path)? {
        Some(marker) if !marker.policy_valid => Err(failure("invalid active-session lock policy")),
        Some(marker) => Ok(marker.lock_on_disconnect),
        None => Ok(true),
    }
}

pub fn set_disconnect_lock_policy(path: &Path, lock_on_disconnect: bool) -> io::Result<()> {
    let Some(previous) = read(path)? else {
        return Err(failure("active-session marker missing"));
    };
    if !previous.policy_valid {
        return Err(failure("invalid active-session lock policy"));
    }
    if select()? != previous.identity {
        return Err(failure("active desktop changed; policy update refused"));
    }
    if inspect(&previous.identity.session, false)? != previous.identity {
        return Err(failure("active-session identity changed"));
    }
    if previous.lock_on_disconnect != lock_on_disconnect {
        replace_policy(path, lock_on_disconnect)?;
    }
    Ok(())
}

/// Keep the exact login identity durable until all display recovery succeeds.
pub fn secure_pending(path: &Path, required: bool) -> io::Result<()> {
    recover_mode(path, required)
}

pub fn finish_pending(path: &Path) -> io::Result<()> {
    let Some(previous) = read(path)? else {
        return Ok(());
    };
    if !previous.policy_valid {
        return Err(failure(
            "invalid active-session lock policy; recovery retained",
        ));
    }
    if previous.lock_on_disconnect {
        verify_secure_identity(&previous.identity)?;
    } else {
        if select()? != previous.identity {
            return Err(failure("active desktop changed; recovery retained"));
        }
        release_input()?;
        if inspect(&previous.identity.session, false)? != previous.identity {
            return Err(failure("session identity changed; recovery retained"));
        }
    }
    clear_marker(path)
}

/// Read-only revalidation for a closed generation that has already locked.
/// Local unlock must stop cleanup rather than issue another lock request.
pub fn verify_pending_secure(path: &Path) -> io::Result<()> {
    let previous = read(path)?.ok_or_else(|| failure("recovery marker missing"))?;
    if !previous.policy_valid {
        return Err(failure(
            "invalid active-session lock policy; recovery retained",
        ));
    }
    if select()? != previous.identity {
        return Err(failure("active desktop changed; recovery retained"));
    }
    verify_secure_identity(&previous.identity)
}

fn verify_secure_identity(previous: &Identity) -> io::Result<()> {
    if inspect(&previous.session, false)? != *previous {
        return Err(failure(
            "session identity changed; recovery marker retained",
        ));
    }
    let secure = if let Some(native) = native_shell_path() {
        secure_status(&shell_call(&native, "status")?)?
    } else {
        query(&[
            "show-session",
            &previous.session,
            "--property=LockedHint",
            "--value",
        ])?
        .trim()
            == "yes"
    };
    if !secure {
        return Err(failure(
            "session no longer locked; recovery marker retained",
        ));
    }
    Ok(())
}

fn shell_call(program: &Path, method: &str) -> io::Result<String> {
    let result = Command::new("timeout")
        .args(["--kill-after=1s", "2s"])
        .arg(program)
        .args(["lock", method])
        .output()?;
    if !result.status.success() {
        return Err(failure("Omarchy lock service unavailable; marker retained"));
    }
    String::from_utf8(result.stdout).map_err(|_| failure("invalid Omarchy lock response"))
}

fn native_shell_path() -> Option<std::path::PathBuf> {
    std::env::var_os("PATH").and_then(|paths| {
        std::env::split_paths(&paths)
            .map(|directory| directory.join("omarchy-shell"))
            .find(|path| path.is_file())
    })
}

pub fn desktop_locked() -> io::Result<bool> {
    let Some(program) = native_shell_path() else {
        return Ok(false);
    };
    let response = shell_call(&program, "status")?;
    let value: serde_json::Value =
        serde_json::from_str(&response).map_err(|_| failure("invalid native desktop status"))?;
    let secure = secure_status(&response)?;
    Ok(secure
        || ["locked", "requested", "pending"]
            .iter()
            .any(|key| value[key].as_bool() == Some(true)))
}

fn secure_status(response: &str) -> io::Result<bool> {
    let value: serde_json::Value =
        serde_json::from_str(response).map_err(|_| failure("invalid Omarchy lock status"))?;
    value
        .get("secure")
        .and_then(|v| v.as_bool())
        .ok_or_else(|| failure("Omarchy lock status missing compositor confirmation"))
}

fn lock_omarchy(program: &Path) -> io::Result<()> {
    // Display restoration may need another attempt after the native lock has
    // already succeeded. Observe compositor confirmation before requesting a
    // new lock, so a recovery retry does not disturb an existing secure locker.
    let initial = shell_call(program, "status")?;
    if secure_status(&initial)? {
        return Ok(());
    }
    let status: serde_json::Value =
        serde_json::from_str(&initial).map_err(|_| failure("invalid Omarchy lock status"))?;
    let pending = ["requested", "pending", "locked"]
        .iter()
        .try_fold(false, |pending, key| match status.get(key) {
            None => Ok(pending),
            Some(value) => value
                .as_bool()
                .map(|value| pending || value)
                .ok_or_else(|| failure("invalid Omarchy pending lock status")),
        })?;
    // A locker already starting must not be restarted by a recovery tick.
    // Advisory flags suppress duplicate requests, but never confirm security.
    if !pending && shell_call(program, "lock")?.trim() != "ok" {
        return Err(failure("Omarchy refused screen lock; marker retained"));
    }
    let deadline = Instant::now() + Duration::from_secs(3);
    loop {
        // This is WlSessionLock.secure, confirmed by the compositor, rather
        // than a requested flag or logind's advisory LockedHint.
        if secure_status(&shell_call(program, "status")?)? {
            return Ok(());
        }
        if Instant::now() >= deadline {
            return Err(failure(
                "Omarchy compositor lock unconfirmed; marker retained",
            ));
        }
        std::thread::sleep(Duration::from_millis(50));
    }
}

fn recover_mode(path: &Path, required: bool) -> io::Result<()> {
    let Some(previous) = read(path)? else {
        return if required {
            Err(failure("active-session marker missing; lock unconfirmed"))
        } else {
            Ok(())
        };
    };
    if !previous.policy_valid {
        return Err(failure(
            "invalid active-session lock policy; recovery retained",
        ));
    }
    // Session IDs may be reused. Never substitute whichever session is active now.
    if inspect(&previous.identity.session, false)? != previous.identity {
        return Err(failure("active-session identity changed; recovery refused"));
    }
    let release_result = release_input();
    if !previous.lock_on_disconnect {
        return release_result;
    }
    let native_shell = native_shell_path();
    if let Some(native_shell) = native_shell {
        // Native shell IPC targets a display, unlike loginctl. Refuse an
        // ambiguous/inactive desktop rather than locking another session.
        if select()? != previous.identity {
            return Err(failure("active desktop changed; native lock refused"));
        }
        lock_omarchy(&native_shell)?;
    } else {
        // A failed lock command retains the marker for watchdog retry. Only poll
        // after an accepted command; release failure never prevents the attempt.
        query(&["lock-session", &previous.identity.session])?;
        let deadline = Instant::now() + Duration::from_secs(3);
        let lock_confirmed = loop {
            match query(&[
                "show-session",
                &previous.identity.session,
                "--property=LockedHint",
                "--value",
            ]) {
                Ok(value) if value.trim() == "yes" => break true,
                Ok(_) | Err(_) => {}
            }
            if Instant::now() >= deadline {
                break false;
            }
            std::thread::sleep(Duration::from_millis(200));
        };
        if !lock_confirmed {
            return Err(failure("session lock not confirmed; marker retained"));
        }
    }
    if inspect(&previous.identity.session, false)? != previous.identity {
        return Err(failure(
            "session identity changed during lock; marker retained",
        ));
    }
    if release_result.is_err() {
        return Err(failure(
            "session locked but mouse release failed; marker retained",
        ));
    }
    Ok(())
}

pub fn release_unlocked(path: &Path) -> io::Result<()> {
    let previous = read(path)?.ok_or_else(|| failure("active-session marker missing"))?;
    if !previous.policy_valid {
        return Err(failure(
            "invalid active-session lock policy; recovery retained",
        ));
    }
    if select()? != previous.identity {
        return Err(failure("active desktop changed; recovery marker retained"));
    }
    release_input()?;
    if inspect(&previous.identity.session, false)? != previous.identity {
        return Err(failure(
            "session identity changed; recovery marker retained",
        ));
    }
    clear_marker(path)?;
    eprintln!("session explicitly disconnected without locking; recovery marker cleared");
    Ok(())
}

fn clear_marker(path: &Path) -> io::Result<()> {
    let directory = File::open(
        path.parent()
            .ok_or_else(|| failure("missing marker directory"))?,
    )?;
    if policy_update_pending(path)? {
        // Keep a secure, identifiable marker until guard removal succeeds.
        // If final marker deletion fails, retries still require the lock.
        let marker = read(path)?.ok_or_else(|| failure("active-session marker missing"))?;
        write_policy_marker(path, &marker.identity, true, &directory)?;
        fs::remove_file(policy_guard(path))?;
        directory.sync_all()?;
    }
    fs::remove_file(path)?;
    if let Err(error) = directory.sync_all() {
        eprintln!("recovery marker removal was not synced; crash recovery may retry: {error}");
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::{symlink, PermissionsExt};

    #[test]
    fn new_marker_write_failure_never_publishes_partial_recovery() {
        for partial in [false, true] {
            let root = std::env::temp_dir().join(format!(
                "omaremote-marker-write-{}-{partial}",
                std::process::id()
            ));
            state_paths::ensure_state_directory(&root).unwrap();
            let path = root.join("active-session");
            let error = publish_new_marker(&path, |file| {
                if partial {
                    file.write_all(b"{")?;
                }
                Err(io::Error::from_raw_os_error(libc::ENOSPC))
            })
            .unwrap_err();
            assert_eq!(error.raw_os_error(), Some(libc::ENOSPC));
            assert!(
                !path.exists(),
                "Failed write published a corrupt live marker"
            );
            assert_eq!(fs::read_dir(&root).unwrap().count(), 0);
            fs::remove_dir_all(root).unwrap();
        }
    }

    #[test]
    fn new_marker_publication_preserves_concurrent_recovery_marker() {
        let root =
            std::env::temp_dir().join(format!("omaremote-marker-race-{}", std::process::id()));
        state_paths::ensure_state_directory(&root).unwrap();
        let path = root.join("active-session");
        let error = publish_new_marker(&path, |file| {
            file.write_all(b"candidate")?;
            file.sync_all()?;
            fs::write(&path, b"other recovery marker")?;
            Ok(())
        })
        .unwrap_err();
        assert_eq!(error.kind(), io::ErrorKind::AlreadyExists);
        assert_eq!(fs::read(&path).unwrap(), b"other recovery marker");
        assert_eq!(fs::read_dir(&root).unwrap().count(), 1);
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn new_marker_is_complete_private_and_readable_after_publication() {
        let root =
            std::env::temp_dir().join(format!("omaremote-marker-publish-{}", std::process::id()));
        state_paths::ensure_state_directory(&root).unwrap();
        let path = root.join("active-session");
        let bytes=br#"{"session":"fixture","uid":"1000","timestamp":"1","boot":"fixture","lock_on_disconnect":true}"#;
        publish_new_marker(&path, |file| {
            file.write_all(bytes)?;
            file.sync_all()
        })
        .unwrap();
        assert!(read(&path).unwrap().unwrap().lock_on_disconnect);
        assert_eq!(fs::read(&path).unwrap(), bytes);
        assert_eq!(fs::read_dir(&root).unwrap().count(), 1);
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn native_lock_requires_compositor_secure_confirmation() {
        assert!(secure_status(r#"{"secure":true}"#).unwrap());
        assert!(!secure_status(r#"{"secure":false,"requested":true,"locked":true}"#).unwrap());
        for invalid in ["missing-pam", "{}", r#"{"secure":"true"}"#, "null"] {
            assert!(secure_status(invalid).is_err());
        }
    }

    #[test]
    fn native_lock_accepts_secure_and_rejects_refusal_failure_or_timeout() {
        let directory =
            std::env::temp_dir().join(format!("omaremote-native-lock-{}", std::process::id()));
        fs::create_dir(&directory).unwrap();
        let program = directory.join("shell-fixture");
        for (script, succeeds) in [
            ("case $2 in lock) echo ok;; status) echo '{\"secure\":true}';; esac", true),
            ("echo missing-pam", false),
            ("exit 1", false),
            ("case $2 in lock) echo ok;; status) echo '{\"secure\":false,\"requested\":true}';; esac", false),
            ("exec sleep 10", false),
        ] {
            fs::write(&program, format!("#!/bin/sh\n{script}\n")).unwrap();
            fs::set_permissions(&program, fs::Permissions::from_mode(0o700)).unwrap();
            let started = Instant::now();
            assert_eq!(lock_omarchy(&program).is_ok(), succeeds);
            assert!(started.elapsed() < Duration::from_secs(6));
        }
        fs::remove_dir_all(directory).unwrap();
    }

    #[test]
    fn pending_native_lock_is_observed_without_duplicate_requests() {
        let directory =
            std::env::temp_dir().join(format!("omaremote-pending-lock-{}", std::process::id()));
        fs::create_dir(&directory).unwrap();
        let program = directory.join("shell-fixture");
        for (pending_status, completes) in [
            (r#"{"secure":false,"requested":true,"pending":true}"#, true),
            (r#"{"secure":false,"requested":true,"pending":true}"#, false),
            (r#"{"secure":false,"pending":"invalid"}"#, false),
        ] {
            let _ = fs::remove_file(directory.join("observed"));
            fs::write(
                &program,
                format!(
                    r##"#!/bin/sh
cd -- "$(dirname -- "$0")" || exit 1
case "$2" in
status)
 if test -f observed && test "{completes}" = true; then echo '{{"secure":true}}'
 else touch observed; printf '%s\n' '{pending_status}'; fi;;
lock) touch duplicate-request; exit 1;;
*) exit 1;;
esac
"##
                ),
            )
            .unwrap();
            fs::set_permissions(&program, fs::Permissions::from_mode(0o700)).unwrap();
            assert_eq!(lock_omarchy(&program).is_ok(), completes);
            assert!(!directory.join("duplicate-request").exists());
        }
        fs::remove_dir_all(directory).unwrap();
    }

    #[test]
    fn native_lock_recovery_preserves_an_already_secure_locker() {
        let directory =
            std::env::temp_dir().join(format!("omaremote-idempotent-lock-{}", std::process::id()));
        fs::create_dir(&directory).unwrap();
        let program = directory.join("shell-fixture");
        fs::write(
            &program,
            r##"#!/bin/sh
cd -- "$(dirname -- "$0")" || exit 1
case "$2" in
status)
    if test -f secure; then echo '{"secure":true}'
    else echo '{"secure":false,"requested":false,"locked":false}'; fi;;
lock) echo request >> requests; touch secure; echo ok;;
*) exit 1;;
esac
"##,
        )
        .unwrap();
        fs::set_permissions(&program, fs::Permissions::from_mode(0o700)).unwrap();
        // Advisory locked/requested flags do not replace secure confirmation.
        lock_omarchy(&program).unwrap();
        for _ in 0..3 {
            lock_omarchy(&program).unwrap();
        }
        assert_eq!(
            fs::read_to_string(directory.join("requests")).unwrap(),
            "request\n"
        );
        // If the native lock disappears, the next recovery must request it.
        fs::remove_file(directory.join("secure")).unwrap();
        lock_omarchy(&program).unwrap();
        assert_eq!(
            fs::read_to_string(directory.join("requests")).unwrap(),
            "request\nrequest\n"
        );
        fs::remove_dir_all(directory).unwrap();
    }

    #[test]
    fn session_properties_are_separate_loginctl_arguments() {
        assert_eq!(SESSION_PROPERTIES.len(), 6);
        assert!(SESSION_PROPERTIES
            .iter()
            .all(|property| property.starts_with("--property=") && !property.contains(',')));
    }

    #[test]
    fn missing_marker_is_only_success_for_idle_recovery() {
        let directory =
            std::env::temp_dir().join(format!("omaremote-missing-marker-{}", std::process::id()));
        let path = directory.join("absent");
        assert!(secure_pending(&path, false).is_ok());
        assert!(secure_pending(&path, true).is_err());
    }

    #[test]
    fn unsafe_markers_and_state_directories_are_rejected() {
        let directory =
            std::env::temp_dir().join(format!("omaremote-marker-safety-{}", std::process::id()));
        fs::create_dir(&directory).unwrap();
        let lease = acquire(&directory).unwrap();
        assert!(acquire(&directory).is_err());
        drop(lease);
        let path = directory.join("active-session");
        symlink(directory.join("not-a-marker"), &path).unwrap();
        assert!(read(&path).is_err());
        fs::remove_file(&path).unwrap();
        fs::write(&path, "{}").unwrap();
        fs::set_permissions(&path, fs::Permissions::from_mode(0o644)).unwrap();
        assert!(read(&path).is_err());
        fs::set_permissions(&path, fs::Permissions::from_mode(0o600)).unwrap();
        assert!(read(&path).is_err()); // malformed identity
        fs::write(&path, vec![b'x'; 4097]).unwrap();
        assert!(read(&path).is_err());
        fs::set_permissions(&directory, fs::Permissions::from_mode(0o777)).unwrap();
        assert!(acquire(&directory).is_err());
        fs::remove_dir_all(directory).unwrap();
    }

    #[test]
    fn marker_policy_defaults_secure_and_malformed_policy_fails_closed() {
        let directory =
            std::env::temp_dir().join(format!("omaremote-marker-policy-{}", std::process::id()));
        fs::create_dir(&directory).unwrap();
        let path = directory.join("active-session");
        fs::write(
            &path,
            r#"{"session":"wayland-1","uid":"1000","timestamp":"1","boot":"boot"}"#,
        )
        .unwrap();
        fs::set_permissions(&path, fs::Permissions::from_mode(0o600)).unwrap();
        assert!(disconnect_lock_policy(&path).unwrap());
        fs::write(
            &path,
            r#"{"session":"wayland-1","uid":"1000","timestamp":"1","boot":"boot","lock_on_disconnect":false}"#,
        )
        .unwrap();
        assert!(!disconnect_lock_policy(&path).unwrap());
        fs::write(policy_guard(&path), []).unwrap();
        assert!(disconnect_lock_policy(&path).unwrap());
        fs::remove_file(policy_guard(&path)).unwrap();
        fs::create_dir(policy_guard(&path)).unwrap(); // remove_file must fail.
        assert!(clear_marker(&path).is_err());
        assert!(disconnect_lock_policy(&path).unwrap());
        fs::remove_dir(policy_guard(&path)).unwrap();
        assert!(disconnect_lock_policy(&path).unwrap());
        clear_marker(&path).unwrap();
        assert!(!path.exists());
        fs::write(
            &path,
            r#"{"session":"wayland-1","uid":"1000","timestamp":"1","boot":"boot","lock_on_disconnect":"false"}"#,
        )
        .unwrap();
        fs::set_permissions(&path, fs::Permissions::from_mode(0o600)).unwrap();
        let retained = fs::read(&path).unwrap();
        assert!(disconnect_lock_policy(&path).is_err());
        assert!(secure_pending(&path, false).is_err());
        assert!(secure_pending(&path, true).is_err());
        assert!(verify_pending_secure(&path).is_err());
        assert!(finish_pending(&path).is_err());
        assert!(release_unlocked(&path).is_err());
        assert!(set_disconnect_lock_policy(&path, false).is_err());
        assert_eq!(fs::read(&path).unwrap(), retained);
        fs::remove_dir_all(directory).unwrap();
    }
}
