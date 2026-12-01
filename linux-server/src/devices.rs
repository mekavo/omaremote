use std::os::unix::fs::OpenOptionsExt;
use std::{
    fs,
    io::{self, Read, Write},
    path::PathBuf,
};

use crate::state_paths;

fn digest(token: &str) -> String {
    ring::digest::digest(&ring::digest::SHA256, token.as_bytes())
        .as_ref()
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect()
}
fn random() -> io::Result<String> {
    let mut bytes = [0; 24];
    fs::File::open("/dev/urandom")?.read_exact(&mut bytes)?;
    Ok(bytes.iter().map(|b| format!("{b:02x}")).collect())
}

/// Owner-only device registry. Only digests, never bearer credentials, persist.
pub struct Registry {
    path: PathBuf,
}
pub fn valid_name(name: &str) -> bool {
    !name.is_empty() && name.len() <= 128 && !name.chars().any(char::is_control)
}
impl Registry {
    pub fn new(path: PathBuf) -> Self {
        Self { path }
    }
    fn exclusive(&self) -> io::Result<fs::File> {
        if let Some(parent) = self.path.parent() {
            state_paths::ensure_state_directory(parent)?;
        }
        let file = fs::OpenOptions::new()
            .read(true)
            .write(true)
            .create(true)
            .truncate(false)
            .mode(0o600)
            .custom_flags(0o400000)
            .open(self.path.with_extension("lock"))?;
        state_paths::validate_private_file(&file, true, "invalid registry lock")?;
        file.lock()?;
        Ok(file)
    }
    fn read(&self) -> io::Result<serde_json::Map<String, serde_json::Value>> {
        state_paths::validate_parent_chain(&self.path)?;
        let file = match fs::OpenOptions::new()
            .read(true)
            .custom_flags(0o400000)
            .open(&self.path)
        {
            Ok(file) => file,
            Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(Default::default()),
            Err(error) => return Err(error),
        };
        state_paths::validate_parent_chain(&self.path)?;
        state_paths::validate_private_file(&file, false, "invalid registry file")?;
        if file.metadata()?.len() > 1024 * 1024 {
            return Err(io::Error::other("invalid registry file"));
        }
        let value: serde_json::Value = serde_json::from_reader(file)
            .map_err(|_| io::Error::other("invalid device registry"))?;
        value
            .as_object()
            .cloned()
            .ok_or_else(|| io::Error::other("invalid registry records"))
    }
    fn write(&self, records: &serde_json::Map<String, serde_json::Value>) -> io::Result<()> {
        if let Some(parent) = self.path.parent() {
            state_paths::ensure_state_directory(parent)?;
        }
        let temporary = self.path.with_extension(format!("{}.tmp", random()?));
        let result = (|| {
            let mut file = fs::OpenOptions::new()
                .write(true)
                .create_new(true)
                .mode(0o600)
                .custom_flags(0o400000)
                .open(&temporary)?;
            file.write_all(&serde_json::to_vec(records).map_err(io::Error::other)?)?;
            file.sync_all()?;
            fs::rename(&temporary, &self.path)?;
            if let Some(parent) = self.path.parent() {
                fs::File::open(parent)?.sync_all()?;
            }
            Ok(())
        })();
        if result.is_err() {
            let _ = fs::remove_file(&temporary);
        }
        result
    }
    pub fn issue(&self, name: &str) -> io::Result<(String, String)> {
        if !valid_name(name) {
            return Err(io::Error::other("invalid device name"));
        }
        let _guard = self.exclusive()?;
        let mut records = self.read()?;
        if records.len() >= 1000 {
            return Err(io::Error::other("device limit reached"));
        }
        let id = random()?;
        let token = random()?;
        records.insert(
            id.clone(),
            serde_json::json!({"name":name,"token_hash":digest(&token)}),
        );
        self.write(&records)?;
        Ok((id, token))
    }
    pub fn name_for_token(&self, token: &str) -> io::Result<Option<String>> {
        if token.len() != 48 || !token.bytes().all(|b| b.is_ascii_hexdigit()) {
            return Ok(None);
        }
        let hash = digest(token);
        Ok(self
            .read()?
            .values()
            .find(|record| record["token_hash"].as_str() == Some(hash.as_str()))
            .and_then(|record| record["name"].as_str())
            .map(str::to_owned))
    }
    pub fn authorized(&self, token: &str) -> bool {
        if token.len() != 48 || !token.bytes().all(|b| b.is_ascii_hexdigit()) {
            return false;
        }
        let hash = digest(token);
        self.read()
            .map(|records| {
                records
                    .values()
                    .any(|record| record["token_hash"].as_str() == Some(hash.as_str()))
            })
            .unwrap_or(false)
    }
    /// Reuse device access only after the caller has authenticated with PAM.
    pub fn reuse_or_issue(&self, previous: &str, name: &str) -> io::Result<(String, String)> {
        if previous.len() == 48 && previous.bytes().all(|b| b.is_ascii_hexdigit()) {
            let hash = digest(previous);
            if let Some((id, _)) = self
                .read()?
                .into_iter()
                .find(|(_, record)| record["token_hash"].as_str() == Some(hash.as_str()))
            {
                return Ok((id, previous.to_owned()));
            }
        }
        self.issue(name)
    }
    pub fn revoke(&self, id: &str) -> io::Result<()> {
        let _guard = self.exclusive()?;
        let mut records = self.read()?;
        if records.remove(id).is_none() {
            return Err(io::Error::other("unknown device"));
        }
        self.write(&records)
    }
    pub fn list(&self) -> io::Result<Vec<(String, String)>> {
        Ok(self
            .read()?
            .iter()
            .map(|(id, record)| {
                (
                    id.clone(),
                    record["name"].as_str().unwrap_or("Unknown").to_owned(),
                )
            })
            .collect())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::PermissionsExt;
    #[test]
    fn device_name_validation_is_bounded_and_control_free() {
        assert!(valid_name("Phone"));
        assert!(!valid_name(""));
        assert!(!valid_name(&"x".repeat(129)));
        assert!(!valid_name("phone\n"));
    }

    #[test]
    fn individual_credentials_survive_reload_and_revoke_independently() {
        let dir = std::env::temp_dir().join(format!("omaremote-devices-{}", random().unwrap()));
        fs::create_dir(&dir).unwrap();
        let path = dir.join("devices.json");
        let registry = Registry::new(path.clone());
        let (first, a) = registry.issue("Phone").unwrap();
        assert_eq!(
            registry.reuse_or_issue(&a, "Phone").unwrap(),
            (first.clone(), a.clone())
        );
        assert_eq!(registry.list().unwrap().len(), 1);
        let (_, b) = registry.issue("Tablet").unwrap();
        assert_ne!(a, b);
        let reloaded = Registry::new(path.clone());
        assert!(reloaded.authorized(&a));
        assert!(reloaded.authorized(&b));
        assert!(!fs::read_to_string(&path).unwrap().contains(&a));
        assert_eq!(
            fs::metadata(&path).unwrap().permissions().mode() & 0o777,
            0o600
        );
        registry.revoke(&first).unwrap();
        assert!(!reloaded.authorized(&a));
        assert!(reloaded.authorized(&b));
        let (replacement, new_token) = registry.reuse_or_issue(&a, "Phone").unwrap();
        assert_ne!(replacement, first);
        assert_ne!(new_token, a);
        fs::write(&path, b"corrupt").unwrap();
        assert!(!reloaded.authorized(&b));
        fs::remove_file(&path).unwrap();
        fs::remove_file(path.with_extension("lock")).unwrap();
        fs::remove_dir(dir).unwrap();
    }
}
