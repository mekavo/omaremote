use std::fs::{self, File, Metadata};
use std::io;
use std::os::unix::fs::{DirBuilderExt, MetadataExt};
use std::path::{Component, Path, PathBuf};

fn failure(message: &str) -> io::Error {
    io::Error::other(message)
}

pub(crate) fn current_uid() -> io::Result<u32> {
    fs::read_to_string("/proc/self/status")?
        .lines()
        .find_map(|line| line.strip_prefix("Uid:")?.split_whitespace().next())
        .ok_or_else(|| failure("cannot determine host UID"))?
        .parse()
        .map_err(|_| failure("invalid host UID"))
}

fn validate_shape(path: &Path) -> io::Result<()> {
    if !path.is_absolute()
        || path
            .components()
            .any(|component| matches!(component, Component::CurDir | Component::ParentDir))
    {
        return Err(failure("state path must be absolute and normalized"));
    }
    Ok(())
}

fn directory_is_trusted(
    is_directory: bool,
    owner: u32,
    mode: u32,
    uid: u32,
    anchor: bool,
    final_directory: bool,
) -> bool {
    if !is_directory {
        return false;
    }
    // Only the exact namespace root is OS infrastructure. Ownership checks
    // cannot establish integrity of the kernel/system image itself.
    if anchor {
        return !final_directory && mode & 0o022 == 0;
    }
    let owner_allowed = owner == uid || owner == 0;
    let root_sticky = owner == 0 && mode & 0o1000 != 0;
    owner_allowed && (mode & 0o022 == 0 || root_sticky) && (!final_directory || owner == uid)
}

fn validate_directory_metadata(metadata: &Metadata, final_directory: bool) -> io::Result<()> {
    if directory_is_trusted(
        metadata.is_dir(),
        metadata.uid(),
        metadata.mode(),
        current_uid()?,
        false,
        final_directory,
    ) {
        Ok(())
    } else {
        Err(failure("state path component is not trusted"))
    }
}

fn validate_existing_chain(
    path: &Path,
    final_directory: bool,
    allow_missing: bool,
) -> io::Result<()> {
    validate_shape(path)?;
    if final_directory && path == Path::new("/") {
        return Err(failure("state directory cannot be the filesystem root"));
    }
    let root = fs::symlink_metadata("/")?;
    if !directory_is_trusted(
        root.is_dir(),
        root.uid(),
        root.mode(),
        current_uid()?,
        true,
        false,
    ) {
        return Err(failure(
            "filesystem root must be a directory not writable by group or other",
        ));
    }
    let mut current = PathBuf::from("/");
    for component in path.components() {
        let Component::Normal(part) = component else {
            continue;
        };
        current.push(part);
        match fs::symlink_metadata(&current) {
            Ok(metadata) => {
                validate_directory_metadata(&metadata, final_directory && current == path)?
            }
            Err(error) if error.kind() == io::ErrorKind::NotFound && allow_missing => break,
            Err(error) if error.kind() == io::ErrorKind::NotFound => return Err(error),
            Err(error) => return Err(error),
        }
    }
    Ok(())
}

pub fn ensure_state_directory(path: &Path) -> io::Result<()> {
    validate_existing_chain(path, false, true)?;
    let mut current = PathBuf::from("/");
    for component in path.components() {
        let Component::Normal(part) = component else {
            continue;
        };
        current.push(part);
        match fs::symlink_metadata(&current) {
            Ok(metadata) => validate_directory_metadata(&metadata, false)?,
            Err(error) if error.kind() == io::ErrorKind::NotFound => {
                fs::DirBuilder::new().mode(0o700).create(&current)?;
            }
            Err(error) => return Err(error),
        }
    }
    validate_state_directory(path)
}

pub fn validate_state_directory(path: &Path) -> io::Result<()> {
    validate_existing_chain(path, true, false)
}

pub fn validate_parent_chain(path: &Path) -> io::Result<()> {
    let parent = path
        .parent()
        .ok_or_else(|| failure("state file has no parent directory"))?;
    validate_existing_chain(parent, false, true)
}

pub fn validate_private_file(file: &File, exact_0600: bool, label: &str) -> io::Result<()> {
    let metadata = file.metadata()?;
    let uid = current_uid()?;
    let mode = metadata.mode() & 0o777;
    if !metadata.is_file()
        || metadata.uid() != uid
        || (exact_0600 && mode != 0o600)
        || (!exact_0600 && mode & 0o077 != 0)
    {
        return Err(failure(label));
    }
    Ok(())
}

pub fn validate_public_file(file: &File, label: &str) -> io::Result<()> {
    let metadata = file.metadata()?;
    let uid = current_uid()?;
    if !metadata.is_file()
        || (metadata.uid() != uid && metadata.uid() != 0)
        || metadata.mode() & 0o022 != 0
    {
        return Err(failure(label));
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::PermissionsExt;

    fn directory(name: &str) -> PathBuf {
        let path = std::env::temp_dir().join(format!(
            "omaremote-state-paths-{name}-{}",
            std::process::id()
        ));
        fs::create_dir(&path).unwrap();
        path
    }

    #[test]
    fn secure_user_directory_and_sticky_tmp_ancestor_are_allowed() {
        let path = directory("secure");
        assert!(validate_state_directory(&path).is_ok());
        fs::remove_dir(path).unwrap();
    }

    #[test]
    fn writable_user_directory_is_rejected() {
        let path = directory("writable");
        fs::set_permissions(&path, fs::Permissions::from_mode(0o777)).unwrap();
        assert!(validate_state_directory(&path).is_err());
        fs::set_permissions(&path, fs::Permissions::from_mode(0o700)).unwrap();
        fs::remove_dir(path).unwrap();
    }

    #[test]
    fn relative_paths_are_rejected() {
        assert!(ensure_state_directory(Path::new("relative-state")).is_err());
    }

    #[test]
    fn filesystem_root_is_not_a_valid_state_directory() {
        assert!(validate_state_directory(Path::new("/")).is_err());
    }

    #[test]
    fn namespace_root_is_a_narrow_os_trust_anchor() {
        assert!(directory_is_trusted(true, 952, 0o555, 1000, true, false));
        assert!(!directory_is_trusted(true, 952, 0o555, 1000, false, false));
        assert!(!directory_is_trusted(true, 0, 0o775, 1000, true, false));
        assert!(!directory_is_trusted(true, 0, 0o777, 1000, true, false));
        assert!(!directory_is_trusted(true, 1000, 0o700, 1000, true, true));
        assert!(directory_is_trusted(true, 0, 0o1777, 1000, false, false));
        assert!(!directory_is_trusted(true, 0, 0o1777, 1000, false, true));
    }

    #[test]
    fn symlinked_normal_ancestor_is_rejected() {
        let path = directory("symlink");
        let target = path.join("target");
        fs::create_dir(&target).unwrap();
        std::os::unix::fs::symlink(&target, path.join("link")).unwrap();
        assert!(ensure_state_directory(&path.join("link/state")).is_err());
        assert!(!target.join("state").exists());
        fs::remove_dir_all(path).unwrap();
    }
}
