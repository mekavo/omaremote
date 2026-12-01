//! Fixed, authenticated new-browser-window action.
//! No remote URL, command or launcher arguments are accepted.
use std::io;
use std::process::{Command, Stdio};

const DEFAULT_TIMEOUT: [&str; 3] = ["--kill-after=0.05s", "0.2s", "omarchy-cmd-default-browser"];
const LAUNCH_TIMEOUT: [&str; 3] = ["--kill-after=0.05s", "0.8s", "/usr/bin/python3"];

// Let GIO interpret desktop-entry quoting/field codes and preserve local profile
// arguments. A desktop action named new-window is insufficient: Brave ships one
// without --new-window. Disable D-Bus activation so the augmented Exec is used.
// Known browser families share this flag; unknown wrappers fail explicitly.
const NEW_WINDOW: &str = r#"
import os,sys
import gi
gi.require_version('Gio', '2.0')
from gi.repository import Gio,GLib
app=Gio.DesktopAppInfo.new(sys.argv[1])
if app is None:
    sys.exit(65)
known={'brave','brave-browser','brave-browser-stable','chromium','chromium-browser',
       'google-chrome','google-chrome-stable','google-chrome-beta','google-chrome-unstable',
       'microsoft-edge','microsoft-edge-stable','vivaldi','vivaldi-stable',
       'firefox','firefox-esr','librewolf','zen','zen-browser','floorp',
       'helium','helium-browser','thorium','thorium-browser'}
if os.path.basename(app.get_executable() or '') not in known:
    sys.exit(64)
entry=GLib.KeyFile()
entry.load_from_file(app.get_filename(),GLib.KeyFileFlags.NONE)
command=entry.get_string('Desktop Entry','Exec')
if len(command)>8192 or any(ord(c)<32 for c in command):
    sys.exit(65)
# Keep the flag before any end-of-options marker. GIO still expands desktop
# field codes; GLib handles the existing quoted profile/path arguments.
parsed,arguments=GLib.shell_parse_argv(command)
if not parsed or not arguments:
    sys.exit(65)
arguments.insert(1,'--new-window')
fields={'%U','%u','%F','%f','%i','%c','%k'}
entry.set_string('Desktop Entry','Exec',' '.join(arg if arg in fields else GLib.shell_quote(arg) for arg in arguments))
entry.set_boolean('Desktop Entry','DBusActivatable',False)
window=Gio.DesktopAppInfo.new_from_keyfile(entry)
if window is None or not window.launch([],Gio.AppLaunchContext()):
    sys.exit(65)
"#;

/// Protocol availability requires the stock discovery helper. A configured
/// default browser is checked by the action itself, not inferred from a version.
pub fn available() -> bool {
    use std::os::unix::fs::PermissionsExt;
    std::env::var_os("PATH")
        .into_iter()
        .flat_map(|value| std::env::split_paths(&value).collect::<Vec<_>>())
        .any(|path| {
            std::fs::metadata(path.join("omarchy-cmd-default-browser"))
                .is_ok_and(|m| m.is_file() && m.permissions().mode() & 0o111 != 0)
        })
}

fn default_browser_id() -> io::Result<String> {
    let output = Command::new("timeout").args(DEFAULT_TIMEOUT).output()?;
    if !output.status.success() || output.stdout.len() > 128 {
        return Err(io::Error::other("default browser discovery unavailable"));
    }
    let id = String::from_utf8_lossy(&output.stdout).trim().to_owned();
    if id.is_empty()
        || !id.ends_with(".desktop")
        || !id
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || b"._-".contains(&byte))
    {
        return Err(io::Error::other("invalid default browser desktop id"));
    }
    Ok(id)
}

pub fn open() -> io::Result<()> {
    let desktop_id = default_browser_id()?;
    // Never focus an existing browser or switch workspaces. Normal compositor
    // placement puts the new window on the workspace active when it maps;
    // user window rules still apply. Do not move arbitrary existing windows.
    // Browser descendants outlive this helper: detach stdio to avoid waiting
    // for inherited output pipes and blocking the active session mutex.
    let status = Command::new("timeout")
        .args(LAUNCH_TIMEOUT)
        .args(["-I", "-c", NEW_WINDOW, &desktop_id])
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .status()?;
    match status.code() {
        Some(0) => Ok(()),
        Some(64) => Err(io::Error::other(
            "new browser window requires a supported Chromium or Firefox-family default browser",
        )),
        _ => Err(io::Error::other(
            "new browser window launch failed; check the default browser installation",
        )),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::Value;

    #[test]
    fn process_fixture_child() {
        if let Ok(expected) = std::env::var("OMAREMOTE_BROWSER_CAPABILITY_EXPECT") {
            assert_eq!(available(), expected == "true");
            return;
        }
        if std::env::var_os("OMAREMOTE_BROWSER_PROCESS_TEST").is_some() {
            let result = open();
            assert_eq!(
                result.is_ok(),
                std::env::var("OMAREMOTE_BROWSER_EXPECT").unwrap() == "ok",
                "{result:?}"
            );
        }
    }

    #[test]
    fn new_windows_preserve_arguments_without_focus_urls_or_pipe_waits() {
        use std::os::unix::fs::PermissionsExt;
        let root =
            std::env::temp_dir().join(format!("omaremote-browser-process-{}", std::process::id()));
        std::fs::create_dir(&root).unwrap();
        struct Cleanup(std::path::PathBuf);
        impl Drop for Cleanup {
            fn drop(&mut self) {
                let _ = std::fs::remove_dir_all(&self.0);
            }
        }
        let _cleanup = Cleanup(root.clone());
        let bin = root.join("bin");
        let data = root.join("data");
        std::fs::create_dir(&bin).unwrap();
        std::fs::create_dir_all(data.join("applications")).unwrap();
        let script = r#"#!/usr/bin/python3
import os,sys,json,time,subprocess
from pathlib import Path
root=Path(os.environ['OMAREMOTE_BROWSER_PROCESS_TEST'])
c=json.loads((root/'case.json').read_text())
name=Path(sys.argv[0]).name
with (root/'events.jsonl').open('a') as f:f.write(json.dumps([name,sys.argv[1:]])+'\n')
if name=='omarchy-cmd-default-browser':
    time.sleep(c.get('delay',0))
    print(c.get('id','test-default.desktop'))
elif name in ('brave','firefox') and c.get('descendant'):
    child=subprocess.Popen([sys.executable,'-c','import time; time.sleep(3)'])
    (root/'descendant-pid').write_text(str(child.pid))
"#;
        for name in [
            "omarchy-cmd-default-browser",
            "hyprctl",
            "brave",
            "firefox",
            "unsupported-browser",
        ] {
            let path = bin.join(name);
            std::fs::write(&path, script).unwrap();
            std::fs::set_permissions(path, std::fs::Permissions::from_mode(0o700)).unwrap();
        }
        // Separate processes isolate PATH mutation from parallel Rust tests.
        let helper = bin.join("omarchy-cmd-default-browser");
        for (mode, expected) in [(0o600, "false"), (0o700, "true")] {
            std::fs::set_permissions(&helper, std::fs::Permissions::from_mode(mode)).unwrap();
            let output = Command::new(std::env::current_exe().unwrap())
                .args(["--exact", "browser::tests::process_fixture_child"])
                .env("PATH", &bin)
                .env("OMAREMOTE_BROWSER_CAPABILITY_EXPECT", expected)
                .output()
                .unwrap();
            assert!(
                output.status.success(),
                "capability fixture failed: {output:?}"
            );
        }
        let cases = [
            (serde_json::json!({}), true, "brave"),
            (serde_json::json!({"browser":"firefox"}), true, "firefox"),
            (
                serde_json::json!({"terminator":true}),
                true,
                "option_terminator",
            ),
            (serde_json::json!({"descendant":true}), true, "descendant"),
            (
                serde_json::json!({"browser":"unsupported-browser"}),
                false,
                "unsupported",
            ),
            (serde_json::json!({"id":"../bad.desktop"}), false, "invalid"),
            (
                serde_json::json!({"id":"missing.desktop"}),
                false,
                "missing",
            ),
            (serde_json::json!({"delay":1}), false, "discovery_timeout"),
        ];
        for (case, success, kind) in cases {
            std::fs::write(root.join("case.json"), case.to_string()).unwrap();
            let browser = case["browser"].as_str().unwrap_or("brave");
            let terminator = if case["terminator"] == true {
                " --"
            } else {
                ""
            };
            std::fs::write(data.join("applications/test-default.desktop"),format!(
                "[Desktop Entry]\nType=Application\nName=Test\nExec={} --profile-directory=\"Personal profile\"{} %U\nDBusActivatable=true\n",bin.join(browser).display(),terminator)).unwrap();
            let events = root.join("events.jsonl");
            let _ = std::fs::remove_file(&events);
            // Two requests must create two new windows, even with existing browser processes.
            for _ in 0..if success { 2 } else { 1 } {
                let started = std::time::Instant::now();
                let output = Command::new(std::env::current_exe().unwrap())
                    .args([
                        "--exact",
                        "browser::tests::process_fixture_child",
                        "--nocapture",
                    ])
                    .env("OMAREMOTE_BROWSER_PROCESS_TEST", &root)
                    .env(
                        "OMAREMOTE_BROWSER_EXPECT",
                        if success { "ok" } else { "error" },
                    )
                    .env("PATH", format!("{}:/usr/bin:/bin", bin.display()))
                    .env("XDG_DATA_HOME", &data)
                    .env("XDG_DATA_DIRS", &data)
                    .output()
                    .unwrap();
                assert!(
                    output.status.success(),
                    "{kind}: {} {}",
                    String::from_utf8_lossy(&output.stdout),
                    String::from_utf8_lossy(&output.stderr)
                );
                assert!(
                    started.elapsed() < std::time::Duration::from_secs(2),
                    "{kind} exceeded ACK budget"
                );
            }
            let deadline = std::time::Instant::now() + std::time::Duration::from_millis(500);
            let calls: Vec<Value> = loop {
                let calls: Vec<Value> = std::fs::read_to_string(&events)
                    .unwrap()
                    .lines()
                    .map(|l| serde_json::from_str(l).unwrap())
                    .collect();
                if !success
                    || calls.iter().filter(|c| c[0] == browser).count() == 2
                    || std::time::Instant::now() > deadline
                {
                    break calls;
                }
                std::thread::sleep(std::time::Duration::from_millis(10));
            };
            assert!(
                calls.iter().all(|c| c[0] != "hyprctl"),
                "Must never focus/switch existing windows"
            );
            let launches: Vec<_> = calls.iter().filter(|c| c[0] == browser).collect();
            assert_eq!(
                launches.len(),
                if success { 2 } else { 0 },
                "{kind}: {calls:?}"
            );
            for launch in launches {
                let arguments = launch[1].as_array().unwrap();
                assert!(
                    arguments.contains(&serde_json::json!("--profile-directory=Personal profile"))
                );
                let flag = arguments.iter().position(|a| a == "--new-window").unwrap();
                if let Some(end) = arguments.iter().position(|a| a == "--") {
                    assert!(
                        flag < end,
                        "{kind}: window flag became a positional argument: {arguments:?}"
                    );
                }
                assert_eq!(arguments.len(), if terminator.is_empty() { 2 } else { 3 });
            }
        }
    }
}
