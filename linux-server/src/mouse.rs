use std::io;
use std::path::Path;
use std::process::{Command, Stdio};

const RELEASE_CODES: [&str; 3] = ["0x80", "0x81", "0x82"];
const PRESS_CODES: [&str; 3] = ["0x40", "0x41", "0x42"];

fn validate(mask: u8) -> io::Result<()> {
    if mask <= 0b111 {
        Ok(())
    } else {
        Err(io::Error::other("invalid mouse button mask"))
    }
}

fn plan_transition(previous: u8, next: u8) -> io::Result<Vec<&'static str>> {
    validate(previous)?;
    validate(next)?;
    let removed = previous & !next;
    let added = next & !previous;
    let mut plan = Vec::new();
    for (bit, code) in RELEASE_CODES.iter().enumerate() {
        if removed & (1 << bit) != 0 {
            plan.push(*code);
        }
    }
    for (bit, code) in PRESS_CODES.iter().enumerate() {
        if added & (1 << bit) != 0 {
            plan.push(*code);
        }
    }
    Ok(plan)
}

fn run_plan_with(ydotool: &Path, plan: &[&str]) -> io::Result<()> {
    if plan.is_empty() {
        return Ok(());
    }
    let status = Command::new("timeout")
        .args(["--signal=TERM", "--kill-after=1s", "2s"])
        .arg(ydotool)
        .args(["click", "--next-delay=1"])
        .args(plan)
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .status()?;
    if status.success() {
        Ok(())
    } else {
        Err(io::Error::other("ydotool mouse transition failed"))
    }
}

pub fn transition(previous: u8, next: u8) -> io::Result<()> {
    let plan = plan_transition(previous, next)?;
    run_plan_with(Path::new("ydotool"), &plan)
}

#[cfg(test)]
thread_local! {
    static TEST_RELEASE_RUNNER: std::cell::RefCell<Option<std::path::PathBuf>> = const { std::cell::RefCell::new(None) };
}

#[cfg(test)]
pub(crate) fn set_test_release_runner(path: Option<std::path::PathBuf>) {
    TEST_RELEASE_RUNNER.with(|value| *value.borrow_mut() = path);
}

pub fn release_all() -> io::Result<()> {
    #[cfg(test)]
    if let Some(path) = TEST_RELEASE_RUNNER.with(|value| value.borrow().clone()) {
        return run_plan_with(&path, &RELEASE_CODES);
    }
    run_plan_with(Path::new("ydotool"), &RELEASE_CODES)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn transition_releases_removed_buttons_before_pressing_added_buttons() {
        assert_eq!(plan_transition(0b101, 0b011).unwrap(), ["0x82", "0x41"]);
        assert_eq!(plan_transition(0, 0b111).unwrap(), ["0x40", "0x41", "0x42"]);
        assert_eq!(plan_transition(0b111, 0).unwrap(), ["0x80", "0x81", "0x82"]);
    }

    #[test]
    fn unchanged_transition_has_no_subprocess_plan() {
        assert!(plan_transition(0, 0).unwrap().is_empty());
        assert!(plan_transition(0b111, 0b111).unwrap().is_empty());
    }

    #[test]
    fn masks_outside_three_buttons_are_rejected() {
        assert!(plan_transition(8, 0).is_err());
        assert!(plan_transition(0, 8).is_err());
        assert!(plan_transition(255, 255).is_err());
    }

    #[test]
    fn release_all_plan_contains_all_release_codes() {
        assert_eq!(RELEASE_CODES, ["0x80", "0x81", "0x82"]);
    }
}
