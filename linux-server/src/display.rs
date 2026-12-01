//! Private display-worker recovery. Network authorization remains in the
//! session handler; no remote caller can choose a helper, path or command.
use serde_json::{json, Value};
use std::fs::{self, OpenOptions};
use std::io::{self, Read, Write};
use std::os::unix::fs::OpenOptionsExt;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
#[cfg(test)]
use std::sync::Mutex;
use std::sync::OnceLock;

#[cfg(test)]
static TEST_HELPER: OnceLock<Mutex<Option<PathBuf>>> = OnceLock::new();
#[cfg(test)]
static TEST_ENABLED: OnceLock<Mutex<bool>> = OnceLock::new();
#[cfg(test)]
static TEST_TRUSTED_ROOT: OnceLock<Mutex<Option<PathBuf>>> = OnceLock::new();
#[cfg(test)]
static TEST_OVERRIDE_LOCK: OnceLock<Mutex<()>> = OnceLock::new();

#[cfg(test)]
pub(crate) fn test_override_lock() -> std::sync::MutexGuard<'static, ()> {
    TEST_OVERRIDE_LOCK
        .get_or_init(|| Mutex::new(()))
        .lock()
        .unwrap()
}

#[cfg(test)]
pub(crate) fn set_test_helper(path: Option<PathBuf>) {
    *TEST_HELPER.get_or_init(|| Mutex::new(None)).lock().unwrap() = path;
}

#[cfg(test)]
pub(crate) fn set_test_enabled(enabled: bool) {
    *TEST_ENABLED
        .get_or_init(|| Mutex::new(false))
        .lock()
        .unwrap() = enabled;
}

/// Test-only path injection for disposable subprocess fixtures. Production
/// helper and state paths always use the normal trust-chain checks below.
#[cfg(test)]
pub(crate) fn set_test_trusted_root(root: Option<PathBuf>) {
    *TEST_TRUSTED_ROOT
        .get_or_init(|| Mutex::new(None))
        .lock()
        .unwrap() = root;
}

pub const POLICY_VERSION: u32 = 2;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Layout {
    pub width: u32,
    pub height: u32,
    pub scale: u32,
}

impl Layout {
    pub fn from_start(body: &str) -> io::Result<Option<Self>> {
        let value: Value = if body.trim().is_empty() {
            json!({})
        } else {
            serde_json::from_str(body).map_err(|_| {
                io::Error::new(io::ErrorKind::InvalidInput, "invalid desktop layout")
            })?
        };
        let object = value
            .as_object()
            .filter(|o| o.keys().all(|k| k == "layout"))
            .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "invalid media request"))?;
        let Some(value) = object.get("layout") else {
            return Ok(None);
        };
        if value.as_object().is_none_or(|o| {
            o.len() != 3
                || !o
                    .keys()
                    .all(|k| matches!(k.as_str(), "width" | "height" | "scale"))
        }) {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "invalid desktop layout",
            ));
        }
        let field = |key: &str| {
            value[key]
                .as_u64()
                .and_then(|v| u32::try_from(v).ok())
                .ok_or_else(|| {
                    io::Error::new(io::ErrorKind::InvalidInput, "invalid desktop layout")
                })
        };
        let layout = Self {
            width: field("width")?,
            height: field("height")?,
            scale: field("scale")?,
        };
        if !(200..=2560).contains(&layout.width)
            || !(200..=2560).contains(&layout.height)
            || !layout.width.is_multiple_of(2)
            || !layout.height.is_multiple_of(2)
            || layout.width as u64 * layout.height as u64 > 4_096_000
            || !(100..=200).contains(&layout.scale)
            || !(layout.width * 100).is_multiple_of(layout.scale)
            || !(layout.height * 100).is_multiple_of(layout.scale)
        {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "invalid desktop layout",
            ));
        }
        Ok(Some(layout))
    }
    pub fn json(self) -> Value {
        json!({"width":self.width,"height":self.height,"scale":self.scale})
    }
}

#[derive(Clone)]
pub struct Output {
    pub name: String,
    pub layout: Layout,
}

pub fn enabled() -> bool {
    #[cfg(test)]
    if *TEST_ENABLED
        .get_or_init(|| Mutex::new(false))
        .lock()
        .unwrap()
    {
        return true;
    }
    // Retained only as a compatibility argument for old service units. The
    // adaptive-output feature is retired; journals/recovery helpers remain
    // available for cleanup of sessions created by older releases.
    false
}

#[derive(Debug, PartialEq, Eq)]
pub struct Policy {
    scale: Option<u32>,
    reason: &'static str,
}

impl Policy {
    fn from_worker(value: &Value) -> io::Result<Self> {
        let invalid = || io::Error::other("invalid display capabilities");
        if value.as_object().is_none_or(|o| o.len() != 3) || value["ok"] != true {
            return Err(invalid());
        }
        match value["supported"].as_bool() {
            Some(true) => {
                let scale = value["scale"]
                    .as_u64()
                    .filter(|s| (100..=200).contains(s))
                    .ok_or_else(invalid)?;
                Ok(Self {
                    scale: Some(scale as u32),
                    reason: "",
                })
            }
            Some(false) => {
                let reason = match value["reason"].as_str() {
                    Some("mixed_scale_displays") => "mixed_scale_displays",
                    Some("display_scale_unsupported") => "display_scale_unsupported",
                    Some("gaming_active") => "gaming_active",
                    Some("resizing_inhibited") => "resizing_inhibited",
                    Some("resize_detection_unavailable") => "resize_detection_unavailable",
                    Some("unsupported_display_topology") => "unsupported_display_topology",
                    _ => return Err(invalid()),
                };
                Ok(Self {
                    scale: None,
                    reason,
                })
            }
            _ => Err(invalid()),
        }
    }
    pub fn json(&self) -> Value {
        match self.scale {
            Some(scale) => json!({"supported":true,"scale":scale}),
            None => json!({"supported":false,"reason":self.reason}),
        }
    }
    fn accepts(&self, layout: Layout) -> bool {
        self.scale == Some(layout.scale)
    }
}

/// Authenticated read-only capability operation, bounded independently of media
/// launches. Public health never executes a helper or changes desktop state.
pub fn policy(directory: &Path) -> io::Result<Policy> {
    if !enabled() {
        return Ok(Policy {
            scale: None,
            reason: "disabled",
        });
    }
    static LIMIT: OnceLock<crate::connections::WorkerLimit> = OnceLock::new();
    let _permit = LIMIT
        .get_or_init(|| crate::connections::WorkerLimit::new(1))
        .acquire()
        .ok_or_else(|| io::Error::new(io::ErrorKind::WouldBlock, "display capabilities busy"))?;
    Policy::from_worker(&invoke(
        directory,
        &helper_path()?,
        &json!({"op":"capabilities"}),
    )?)
}

pub fn check_policy(directory: &Path, requested: Layout) -> io::Result<()> {
    let policy = policy(directory)?;
    if policy.accepts(requested) {
        Ok(())
    } else {
        Err(io::Error::new(
            io::ErrorKind::Unsupported,
            match policy.reason {
                "gaming_active" | "resizing_inhibited" | "resize_detection_unavailable" => {
                    "desktop_resize_inhibited"
                }
                _ => "desktop scale unavailable",
            },
        ))
    }
}

/// This category is reserved for a guard denial before the first compositor
/// write; the worker restores any staged journal before reporting it.
pub fn resize_inhibited(error: &io::Error) -> bool {
    error.kind() == io::ErrorKind::Unsupported && error.to_string() == "desktop_resize_inhibited"
}

pub fn resource() -> io::Result<String> {
    let mut bytes = [0u8; 24];
    fs::File::open("/dev/urandom")?.read_exact(&mut bytes)?;
    Ok(bytes.iter().map(|b| format!("{b:02x}")).collect())
}

pub fn configure(directory: &Path, requested: Layout, resource: &str) -> io::Result<Output> {
    if !enabled() {
        return Err(io::Error::new(
            io::ErrorKind::Unsupported,
            "adaptive display disabled",
        ));
    }
    let value = invoke(
        directory,
        &helper_path()?,
        &json!({"op":"configure","width":requested.width,"height":requested.height,"scale":requested.scale,"lease":resource}),
    )?;
    let name = value["output"]
        .as_str()
        .filter(|name| {
            name.len() == 42
                && name.starts_with("OMAREMOTE-")
                && name[10..]
                    .bytes()
                    .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
        })
        .ok_or_else(|| io::Error::other("invalid managed output"))?;
    if value.as_object().is_none_or(|o| o.len() != 5)
        || value["width"].as_u64() != Some(requested.width as u64)
        || value["height"].as_u64() != Some(requested.height as u64)
        || value["scale"].as_u64() != Some(requested.scale as u64)
    {
        return Err(io::Error::other("desktop layout not confirmed"));
    }
    Ok(Output {
        name: name.to_owned(),
        layout: requested,
    })
}

fn helper_path() -> io::Result<PathBuf> {
    #[cfg(test)]
    if let Some(path) = TEST_HELPER
        .get_or_init(|| Mutex::new(None))
        .lock()
        .unwrap()
        .clone()
    {
        return Ok(path);
    }
    let arguments: Vec<_> = std::env::args().collect();
    match arguments
        .windows(2)
        .find(|args| args[0] == "--display-helper")
    {
        Some(args) => Ok(PathBuf::from(&args[1])),
        None => Ok(std::env::current_exe()?
            .with_file_name("desktop")
            .join("display_worker.py")),
    }
}

fn invoke(directory: &Path, helper: &Path, request: &Value) -> io::Result<Value> {
    #[cfg(test)]
    let test_trusted = TEST_TRUSTED_ROOT
        .get_or_init(|| Mutex::new(None))
        .lock()
        .unwrap()
        .clone()
        .is_some_and(|root| directory.starts_with(&root) && helper.starts_with(&root));
    #[cfg(not(test))]
    let test_trusted = false;
    if !test_trusted {
        crate::state_paths::validate_state_directory(directory)?;
        crate::state_paths::validate_parent_chain(helper)?;
    }
    let file = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(helper)?;
    crate::state_paths::validate_public_file(&file, "untrusted display helper")?;
    let bytes = serde_json::to_vec(request)?;
    if bytes.len() > 4096 {
        return Err(io::Error::other("display request too large"));
    }
    // timeout owns the worker's process group, including in-flight hyprctl
    // calls. Killing only the Python parent could permit a late display change.
    let mut child = Command::new("timeout")
        .args(["--kill-after=1s", "8s", "/usr/bin/python3"])
        .arg(helper)
        .env("OMAREMOTE_STATE_DIR", directory)
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()?;
    let write = child
        .stdin
        .take()
        .ok_or_else(|| io::Error::other("display pipe unavailable"))?
        .write_all(&bytes);
    let mut response = Vec::new();
    let read = child
        .stdout
        .take()
        .ok_or_else(|| io::Error::other("display pipe unavailable"))?
        .take(2049)
        .read_to_end(&mut response);
    let status = child.wait()?;
    write?;
    read?;
    // The worker exits 1 for domain failures. Preserve only known categories;
    // arbitrary helper output must never reach logs (or remote error bodies).
    if status.code() == Some(1) && response.len() <= 2048 {
        if let Ok(value) = serde_json::from_slice::<Value>(&response) {
            if let Some(category) = worker_failure_category(&value) {
                eprintln!("display_operation_failed: {category}; recovery retained");
                if matches!(
                    category,
                    "gaming_active" | "resizing_inhibited" | "resize_detection_unavailable"
                ) {
                    return Err(io::Error::new(
                        io::ErrorKind::Unsupported,
                        "desktop_resize_inhibited",
                    ));
                }
                return Err(io::Error::other(category));
            }
        }
    }
    if !status.success() || response.len() > 2048 {
        return Err(io::Error::other(
            "display operation unconfirmed; recovery retained",
        ));
    }
    let value: Value = serde_json::from_slice(&response)
        .map_err(|_| io::Error::other("invalid display response"))?;
    if value["ok"] != true {
        return Err(io::Error::other(
            "display operation failed; recovery retained",
        ));
    }
    Ok(value)
}

fn worker_failure_category(value: &Value) -> Option<&'static str> {
    let object = value.as_object()?;
    if object.len() != 2 || value["ok"] != false {
        return None;
    }
    match value["error"].as_str()? {
        "display_topology_changed_recovery_retained" => {
            Some("display_topology_changed_recovery_retained")
        }
        "display_backend_unavailable" => Some("display_backend_unavailable"),
        "omarchy_workspace_adopt_unconfirmed" => Some("omarchy_workspace_adopt_unconfirmed"),
        "omarchy_workspace_client_identity" => Some("omarchy_workspace_client_identity"),
        "omarchy_workspace_eval_failed" => Some("omarchy_workspace_eval_failed"),
        "omarchy_workspace_restore_client_moved" => Some("omarchy_workspace_restore_client_moved"),
        "omarchy_workspace_restore_collision" => Some("omarchy_workspace_restore_collision"),
        "omarchy_workspace_restore_foreign_placement" => {
            Some("omarchy_workspace_restore_foreign_placement")
        }
        "omarchy_workspace_restore_identity" => Some("omarchy_workspace_restore_identity"),
        "omarchy_workspace_restore_new_app" => Some("omarchy_workspace_restore_new_app"),
        "omarchy_workspace_restore_new_app_collision" => {
            Some("omarchy_workspace_restore_new_app_collision")
        }
        "omarchy_workspace_restore_new_app_unconfirmed" => {
            Some("omarchy_workspace_restore_new_app_unconfirmed")
        }
        "omarchy_workspace_restore_shift_collision" => {
            Some("omarchy_workspace_restore_shift_collision")
        }
        "omarchy_workspace_restore_shift_foreign" => {
            Some("omarchy_workspace_restore_shift_foreign")
        }
        "omarchy_workspace_restore_shift_invalid" => {
            Some("omarchy_workspace_restore_shift_invalid")
        }
        "omarchy_workspace_restore_unconfirmed" => Some("omarchy_workspace_restore_unconfirmed"),
        "omarchy_workspace_target_bank_full" => Some("omarchy_workspace_target_bank_full"),
        "omarchy_workspace_target_collision" => Some("omarchy_workspace_target_collision"),
        "omarchy_workspace_clients_invalid" => Some("omarchy_workspace_clients_invalid"),
        "omarchy_workspace_clients_unavailable" => Some("omarchy_workspace_clients_unavailable"),
        "invalid_workspace_recovery" => Some("invalid_workspace_recovery"),
        "workspace_bank_plan_missing" => Some("workspace_bank_plan_missing"),
        "display_configuration_failed" => Some("display_configuration_failed"),
        "display_creation_failed" => Some("display_creation_failed"),
        "display_removal_failed" => Some("display_removal_failed"),
        "display_restore_not_confirmed" => Some("display_restore_not_confirmed"),
        "display_recovery_identity_mismatch" => Some("display_recovery_identity_mismatch"),
        "display_recovery_ownership_conflict" => Some("display_recovery_ownership_conflict"),
        "desktop_scale_unavailable" => Some("desktop_scale_unavailable"),
        "gaming_active" => Some("gaming_active"),
        "resizing_inhibited" => Some("resizing_inhibited"),
        "resize_detection_unavailable" => Some("resize_detection_unavailable"),
        "workspace_moved_locally_recovery_retained" => {
            Some("workspace_moved_locally_recovery_retained")
        }
        "workspace_changed_during_handoff" => Some("workspace_changed_during_handoff"),
        "workspace_handoff_not_confirmed" => Some("workspace_handoff_not_confirmed"),
        "workspace_blank_not_confirmed" => Some("workspace_blank_not_confirmed"),
        "workspace_identity_changed_recovery_retained" => {
            Some("workspace_identity_changed_recovery_retained")
        }
        "workspace_focus_not_confirmed" => Some("workspace_focus_not_confirmed"),
        "workspace_handoff_failed" => Some("workspace_handoff_failed"),
        "workspace_focus_failed" => Some("workspace_focus_failed"),
        _ => None,
    }
}

/// Called only after native locking (or before listener startup). A display
/// journal, including a dangling symlink, is never silently treated as absent.
pub fn recover(directory: &Path) -> io::Result<()> {
    let state = directory.join("desktop-layout");
    match fs::symlink_metadata(&state) {
        Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(()),
        Err(error) => return Err(error),
        Ok(_) => crate::state_paths::validate_state_directory(&state)?,
    }
    let mut recovery_needed = false;
    for receipt in [
        "display-recovery.json",
        "shade.json",
        "take-control-bind.json",
    ] {
        match fs::symlink_metadata(state.join(receipt)) {
            Ok(_) => recovery_needed = true,
            Err(error) if error.kind() == io::ErrorKind::NotFound => (),
            Err(error) => return Err(error),
        }
    }
    if !recovery_needed {
        return Ok(());
    }
    let value = invoke(directory, &helper_path()?, &json!({"op":"recover"}))?;
    if value.as_object().is_none_or(|object| object.len() != 1) {
        return Err(io::Error::other("display recovery not confirmed"));
    }
    crate::state_paths::validate_state_directory(&state)?;
    match fs::symlink_metadata(state.join("display-recovery.json")) {
        Err(error) if error.kind() == io::ErrorKind::NotFound => Ok(()),
        Err(error) => Err(error),
        Ok(_) => Err(io::Error::other("display recovery not confirmed")),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::PermissionsExt;
    #[test]
    fn policy_is_strict_and_never_silently_changes_requested_scale() {
        let policy = Policy::from_worker(&json!({"ok":true,"supported":true,"scale":160})).unwrap();
        assert_eq!(policy.json(), json!({"supported":true,"scale":160}));
        assert!(policy.accepts(Layout {
            width: 1440,
            height: 1840,
            scale: 160
        }));
        assert!(!policy.accepts(Layout {
            width: 1440,
            height: 1840,
            scale: 100
        }));
        let no = Policy::from_worker(
            &json!({"ok":true,"supported":false,"reason":"mixed_scale_displays"}),
        )
        .unwrap();
        assert!(!no.accepts(Layout {
            width: 1440,
            height: 1840,
            scale: 160
        }));
        for value in [
            json!({"ok":true,"supported":true,"scale":true}),
            json!({"ok":true,"supported":true,"scale":160.0}),
            json!({"ok":true,"supported":true,"scale":201}),
            json!({"ok":true,"supported":"true","scale":160}),
            json!({"ok":false,"supported":true,"scale":160}),
            json!({"ok":true,"supported":true,"scale":160,"output":"eDP-1"}),
            json!({"ok":true,"supported":false,"reason":"untrusted arbitrary message"}),
        ] {
            assert!(Policy::from_worker(&value).is_err(), "{value}");
        }
    }
    #[test]
    fn inhibition_categories_are_bounded_and_never_accept_a_layout() {
        for reason in [
            "gaming_active",
            "resizing_inhibited",
            "resize_detection_unavailable",
            "unsupported_display_topology",
        ] {
            let policy =
                Policy::from_worker(&json!({"ok":true,"supported":false,"reason":reason})).unwrap();
            assert_eq!(policy.json(), json!({"supported":false,"reason":reason}));
            assert!(!policy.accepts(Layout {
                width: 800,
                height: 1200,
                scale: 100
            }));
        }
    }
    #[test]
    fn layout_request_is_strict_bounded_and_optional_for_legacy_clients() {
        assert_eq!(Layout::from_start("{}").unwrap(), None);
        assert_eq!(
            Layout::from_start(r#"{"layout":{"width":1440,"height":1840,"scale":100}}"#).unwrap(),
            Some(Layout {
                width: 1440,
                height: 1840,
                scale: 100
            })
        );
        for value in [
            json!({"layout":null}),
            json!({"layout":{"width":1300,"height":800,"scale":150}}),
            json!({"layout":{"width":true,"height":1840,"scale":100}}),
            json!({"layout":{"width":2560,"height":2560,"scale":100}}),
            json!({"layout":{"width":1441,"height":1840,"scale":100}}),
            json!({"output":"eDP-1"}),
        ] {
            assert!(Layout::from_start(&value.to_string()).is_err());
        }
    }
    struct Fixture(PathBuf);
    impl Fixture {
        fn new() -> Self {
            let path = std::env::temp_dir().join(format!(
                "omaremote-display-rpc-{}-{}",
                std::process::id(),
                std::time::SystemTime::now()
                    .duration_since(std::time::UNIX_EPOCH)
                    .unwrap()
                    .as_nanos()
            ));
            fs::create_dir(&path).unwrap();
            fs::set_permissions(&path, fs::Permissions::from_mode(0o700)).unwrap();
            Self(path)
        }
        fn script(&self, contents: &str) -> PathBuf {
            let file = self.0.join("worker.py");
            fs::write(&file, contents).unwrap();
            file
        }
    }
    impl Drop for Fixture {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    #[test]
    fn private_stdio_roundtrip_and_failed_or_unbounded_worker_are_rejected() {
        let fixture = Fixture::new();
        let helper = fixture.script("import sys,json\nv=json.load(sys.stdin)\nprint(json.dumps({'ok':v=={'op':'recover'}}))\n");
        assert_eq!(
            invoke(&fixture.0, &helper, &json!({"op":"recover"})).unwrap(),
            json!({"ok":true})
        );
        for body in [
            "print('{broken')",
            "print('{\"ok\":false}')",
            "print('x'*2049)",
            "raise SystemExit(1)",
        ] {
            fixture.script(body);
            assert!(invoke(&fixture.0, &helper, &json!({"op":"recover"})).is_err());
        }
    }

    #[test]
    fn failed_worker_preserves_only_known_diagnostics() {
        let fixture = Fixture::new();
        let helper = fixture.script(
            "import sys,json\njson.load(sys.stdin)\nprint(json.dumps({'ok':False,'error':'display_topology_changed_recovery_retained'}))\nsys.exit(1)",
        );
        assert_eq!(
            invoke(&fixture.0, &helper, &json!({"op":"recover"}))
                .unwrap_err()
                .to_string(),
            "display_topology_changed_recovery_retained"
        );
        // A bank reconciliation can rename a workspace during recovery.
        // Preserve that bounded category instead of reporting an unexplained
        // generic worker failure; arbitrary payload text must still be hidden.
        fixture.script("import sys,json\njson.load(sys.stdin)\nprint(json.dumps({'ok':False,'error':'workspace_identity_changed_recovery_retained'}))\nsys.exit(1)");
        assert_eq!(
            invoke(&fixture.0, &helper, &json!({"op":"recover"}))
                .unwrap_err()
                .to_string(),
            "workspace_identity_changed_recovery_retained"
        );
        for code in [
            "invalid_workspace_recovery",
            "workspace_bank_plan_missing",
            "omarchy_workspace_restore_unconfirmed",
            "omarchy_workspace_client_identity",
            "display_backend_unavailable",
        ] {
            assert_eq!(
                worker_failure_category(&json!({"ok":false,"error":code})),
                Some(code)
            );
        }
        for value in [
            json!({"ok":false,"error":"sensitive arbitrary helper text"}),
            json!({"ok":true,"error":"display_configuration_failed"}),
            json!({"ok":false,"error":"display_configuration_failed","extra":"secret"}),
            json!({"ok":false,"error":true}),
        ] {
            assert_eq!(worker_failure_category(&value), None);
        }
        fixture.script("import sys\nprint('{\"ok\":false,\"error\":\"sensitive arbitrary helper text\"}')\nsys.exit(1)");
        let error = invoke(&fixture.0, &helper, &json!({"op":"recover"})).unwrap_err();
        assert!(!error.to_string().contains("sensitive"));
    }

    #[test]
    fn no_intent_is_noop_but_symlinked_helpers_never_run() {
        let fixture = Fixture::new();
        assert!(recover(&fixture.0).is_ok());
        let target = fixture.script("print('{\"ok\":true}')");
        let link = fixture.0.join("link.py");
        std::os::unix::fs::symlink(target, &link).unwrap();
        assert!(invoke(&fixture.0, &link, &json!({"op":"recover"})).is_err());
        let state = fixture.0.join("desktop-layout");
        std::os::unix::fs::symlink(&fixture.0, &state).unwrap();
        assert!(recover(&fixture.0).is_err());
    }
}
