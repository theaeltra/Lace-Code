use std::fmt;

use sha2::{Digest, Sha256};

/// The host program bundled with the app.
pub struct HostBinary {
    pub(crate) version: String,
    pub(crate) sha256: String,
    pub(crate) bytes: Vec<u8>,
}

/// The version names a folder and is written into a script.
#[derive(Debug)]
pub struct InvalidVersion;

impl fmt::Display for InvalidVersion {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("the host version contains characters that are not allowed")
    }
}

impl std::error::Error for InvalidVersion {}

impl HostBinary {
    pub fn new(version: &str, bytes: Vec<u8>) -> Result<Self, InvalidVersion> {
        let allowed = |b: u8| b.is_ascii_alphanumeric() || b"._-".contains(&b);
        if version.is_empty() || version.starts_with('.') || !version.bytes().all(allowed) {
            return Err(InvalidVersion);
        }
        let sha256 = Sha256::digest(&bytes)
            .iter()
            .map(|b| format!("{b:02x}"))
            .collect();
        Ok(Self {
            version: version.into(),
            sha256,
            bytes,
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn versions_cannot_escape_the_folder_or_the_script() {
        for version in ["dev", "dev-12", "1.0.0", "1.0.0-rc_1"] {
            assert!(HostBinary::new(version, vec![]).is_ok(), "{version}");
        }
        for version in ["", ".", "..", "a/b", "a b", "$(id)", "a;b", "a\nb", "é"] {
            assert!(HostBinary::new(version, vec![]).is_err(), "{version}");
        }
    }
}
