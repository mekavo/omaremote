use std::io::{self, Write};
use std::path::Path;
use std::process::{Command, Stdio};

/// Release only the modifiers this virtual keyboard can inject. This also
/// covers recovery after a host failure interrupted a shortcut midway.
pub fn release_modifiers() -> io::Result<()> {
    let status = Command::new("timeout")
        .args([
            "--kill-after=1s",
            "2s",
            "ydotool",
            "key",
            "--key-delay=0",
            "29:0",
            "56:0",
            "42:0",
            "125:0",
        ])
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .status()?;
    if status.success() {
        Ok(())
    } else {
        Err(io::Error::other("virtual modifier release failed"))
    }
}

/// Text may contain secrets. Keep it out of argv and the user's clipboard.
pub fn type_text(text: &str) -> io::Result<()> {
    run_text(Path::new("wtype"), text)
}

fn run_text(wtype: &Path, text: &str) -> io::Result<()> {
    // This also bounds the pipe write below Linux's minimum pipe capacity.
    if text.len() > 4096 {
        return Err(io::Error::other("text exceeds input limit"));
    }
    let mut child = Command::new("timeout")
        .args(["--kill-after=1s", "3s"])
        .arg(wtype)
        .arg("-")
        .stdin(Stdio::piped())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()?;
    let written = child
        .stdin
        .take()
        .ok_or_else(|| io::Error::other("text pipe unavailable"))
        .and_then(|mut input| input.write_all(text.as_bytes()));
    // The writer is closed before waiting: wtype's stdin mode requires EOF.
    // Reap even when the reader exits early or a write fails.
    let status = child.wait();
    written?;
    if status?.success() {
        Ok(())
    } else {
        Err(io::Error::other(
            "text delivery failed or timed out; partial input is possible",
        ))
    }
}

/// Construct a complete press/release chord from an allowlist. No raw keycodes,
/// executable arguments, or partially validated sequences come from the client.
pub fn chord(value: &str) -> io::Result<Vec<String>> {
    let (key, modifiers) = chord_keys(value)?;
    let mut sequence: Vec<_> = modifiers.iter().map(|code| format!("{code}:1")).collect();
    sequence.extend([format!("{key}:1"), format!("{key}:0")]);
    sequence.extend(modifiers.iter().rev().map(|code| format!("{code}:0")));
    Ok(sequence)
}

pub fn private_chord(value: &str) -> io::Result<(u16, u8)> {
    let (key, modifiers) = chord_keys(value)?;
    let mask = modifiers.iter().fold(0, |mask, code| {
        mask | match code {
            29 => 1,
            56 => 2,
            42 => 4,
            125 => 8,
            _ => unreachable!(),
        }
    });
    Ok((key, mask))
}

fn chord_keys(value: &str) -> io::Result<(u16, Vec<u16>)> {
    let parts: Vec<_> = value.split('+').collect();
    if parts.is_empty() || parts.len() > 5 {
        return Err(invalid());
    }
    let key = code(parts[parts.len() - 1]).ok_or_else(invalid)?;
    let mut modifiers = Vec::new();
    for name in &parts[..parts.len() - 1] {
        let code = match *name {
            "ctrl" => 29,
            "alt" => 56,
            "shift" => 42,
            "meta" => 125,
            _ => return Err(invalid()),
        };
        if modifiers.contains(&code) {
            return Err(invalid());
        }
        modifiers.push(code);
    }
    Ok((key, modifiers))
}

fn invalid() -> io::Error {
    io::Error::other("unsupported keyboard chord")
}

fn code(key: &str) -> Option<u16> {
    Some(match key {
        "a" => 30,
        "b" => 48,
        "c" => 46,
        "d" => 32,
        "e" => 18,
        "f" => 33,
        "g" => 34,
        "h" => 35,
        "i" => 23,
        "j" => 36,
        "k" => 37,
        "l" => 38,
        "m" => 50,
        "n" => 49,
        "o" => 24,
        "p" => 25,
        "q" => 16,
        "r" => 19,
        "s" => 31,
        "t" => 20,
        "u" => 22,
        "v" => 47,
        "w" => 17,
        "x" => 45,
        "y" => 21,
        "z" => 44,
        "1" => 2,
        "2" => 3,
        "3" => 4,
        "4" => 5,
        "5" => 6,
        "6" => 7,
        "7" => 8,
        "8" => 9,
        "9" => 10,
        "0" => 11,
        "enter" => 28,
        "escape" => 1,
        "tab" => 15,
        "backspace" => 14,
        "delete" => 111,
        "left" => 105,
        "right" => 106,
        "up" => 103,
        "down" => 108,
        "home" => 102,
        "end" => 107,
        "pageup" => 104,
        "pagedown" => 109,
        "insert" => 110,
        "space" => 57,
        "minus" => 12,
        "equal" => 13,
        "leftbrace" => 26,
        "rightbrace" => 27,
        "semicolon" => 39,
        "apostrophe" => 40,
        "grave" => 41,
        "backslash" => 43,
        "comma" => 51,
        "dot" => 52,
        "slash" => 53,
        "f1" => 59,
        "f2" => 60,
        "f3" => 61,
        "f4" => 62,
        "f5" => 63,
        "f6" => 64,
        "f7" => 65,
        "f8" => 66,
        "f9" => 67,
        "f10" => 68,
        "f11" => 87,
        "f12" => 88,
        _ => return None,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;
    use std::os::unix::fs::{DirBuilderExt, PermissionsExt};
    use std::path::PathBuf;
    use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
    struct TextFixture {
        directory: PathBuf,
    }
    impl TextFixture {
        fn new() -> Self {
            let directory = std::env::temp_dir().join(format!(
                "omaremote-type-{}-{}",
                std::process::id(),
                SystemTime::now()
                    .duration_since(UNIX_EPOCH)
                    .unwrap()
                    .as_nanos()
            ));
            fs::DirBuilder::new()
                .mode(0o700)
                .create(&directory)
                .unwrap();
            Self { directory }
        }
        fn tool(&self, body: &str) -> PathBuf {
            let path = self.directory.join("wtype");
            fs::write(&path, format!("#!/bin/sh\n{body}")).unwrap();
            fs::set_permissions(&path, fs::Permissions::from_mode(0o700)).unwrap();
            path
        }
    }
    impl Drop for TextFixture {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.directory);
        }
    }
    #[test]
    fn text_uses_stdin_without_argv_or_option_interpretation() {
        let fixture = TextFixture::new();
        let path = fixture.tool(&format!(
            "printf '%s\\0' \"$@\" > '{}'\ncat > '{}'\n",
            fixture.directory.join("args").display(),
            fixture.directory.join("text").display()
        ));
        let text = "--not-an-option café Ω 😀\n\t";
        run_text(&path, text).unwrap();
        assert_eq!(fs::read(fixture.directory.join("args")).unwrap(), b"-\0");
        assert_eq!(
            fs::read_to_string(fixture.directory.join("text")).unwrap(),
            text
        );
        assert!(
            !String::from_utf8(fs::read(fixture.directory.join("args")).unwrap())
                .unwrap()
                .contains(text)
        );
    }
    #[test]
    fn oversized_text_never_starts_a_helper_and_nonzero_status_fails() {
        let fixture = TextFixture::new();
        let marker = fixture.directory.join("started");
        let path = fixture.tool(&format!("touch '{}'\nexit 42\n", marker.display()));
        assert!(run_text(&path, &"x".repeat(4097)).is_err());
        assert!(!marker.exists());
        assert!(run_text(&path, "synthetic input").is_err());
        assert!(marker.exists());
    }
    #[test]
    fn hung_text_helper_is_bounded_and_reaped() {
        let fixture = TextFixture::new();
        let pid = fixture.directory.join("pid");
        let path = fixture.tool(&format!(
            "printf '%s' \"$$\" > '{}'\nexec sleep 10\n",
            pid.display()
        ));
        let started = Instant::now();
        assert!(run_text(&path, "synthetic input").is_err());
        assert!(started.elapsed() < Duration::from_secs(6));
        assert!(!Path::new("/proc")
            .join(fs::read_to_string(pid).unwrap())
            .exists());
    }
    #[test]
    fn modifiers_release_in_reverse_order_and_navigation_is_supported() {
        assert_eq!(private_chord("ctrl+shift+z").unwrap(), (44, 5));
        assert_eq!(private_chord("alt+meta+left").unwrap(), (105, 10));
        assert_eq!(
            chord("ctrl+shift+z").unwrap(),
            ["29:1", "42:1", "44:1", "44:0", "42:0", "29:0"]
        );
        assert_eq!(
            chord("shift+left").unwrap(),
            ["42:1", "105:1", "105:0", "42:0"]
        );
        assert_eq!(chord("backspace").unwrap(), ["14:1", "14:0"]);
        assert_eq!(chord("f12").unwrap(), ["88:1", "88:0"]);
    }
    #[test]
    fn unknown_duplicate_and_partial_chords_never_produce_events() {
        for key in [
            "",
            "ctrl",
            "ctrl+",
            "+a",
            "ctrl+ctrl+a",
            "power",
            "29:1",
            "--help",
            "ctrl+alt+shift+meta+ctrl+a",
        ] {
            assert!(chord(key).is_err(), "{key}");
            assert!(private_chord(key).is_err(), "{key}");
        }
    }
}
