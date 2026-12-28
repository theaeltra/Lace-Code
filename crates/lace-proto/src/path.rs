use std::ffi::OsStr;
use std::os::unix::ffi::OsStrExt;
use std::path::{Path, PathBuf};

use serde::{Deserialize, Deserializer, Serialize, Serializer, de::Error};

use crate::hex;

/// A path or file name. Linux names are bytes, so names that are not UTF-8
/// travel as `{"raw": "<hex>"}` and stay usable.
#[derive(Clone, PartialEq, Eq, Hash, Debug)]
pub struct WirePath(PathBuf);

impl WirePath {
    pub fn as_path(&self) -> &Path {
        &self.0
    }
}

impl<T: Into<PathBuf>> From<T> for WirePath {
    fn from(path: T) -> Self {
        Self(path.into())
    }
}

#[derive(Serialize, Deserialize)]
#[serde(untagged)]
enum Form {
    Text(String),
    Raw { raw: String },
}

impl Serialize for WirePath {
    fn serialize<S: Serializer>(&self, serializer: S) -> Result<S::Ok, S::Error> {
        match self.0.to_str() {
            Some(text) => serializer.serialize_str(text),
            None => Form::Raw {
                raw: hex::encode(self.0.as_os_str().as_bytes()),
            }
            .serialize(serializer),
        }
    }
}

impl<'de> Deserialize<'de> for WirePath {
    fn deserialize<D: Deserializer<'de>>(deserializer: D) -> Result<Self, D::Error> {
        let bytes = match Form::deserialize(deserializer)? {
            Form::Text(text) => text.into_bytes(),
            Form::Raw { raw } => hex::decode(&raw).ok_or_else(|| D::Error::custom("bad hex"))?,
        };
        if bytes.contains(&0) {
            return Err(D::Error::custom("path contains a zero byte"));
        }
        Ok(Self(OsStr::from_bytes(&bytes).into()))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn every_name_round_trips() {
        for bytes in [
            &b"src/main.rs"[..],
            "é 名".as_bytes(),
            b"bad\xff\xfename",
            b"",
        ] {
            let path = WirePath::from(OsStr::from_bytes(bytes));
            let json = serde_json::to_string(&path).unwrap();
            assert_eq!(
                serde_json::from_str::<WirePath>(&json).unwrap(),
                path,
                "{json}"
            );
        }
        assert_eq!(
            serde_json::to_string(&WirePath::from("a")).unwrap(),
            "\"a\""
        );
    }

    #[test]
    fn zero_bytes_and_bad_hex_are_rejected() {
        for json in [r#""a\u0000b""#, r#"{"raw":"00"}"#, r#"{"raw":"zz"}"#, "1"] {
            assert!(serde_json::from_str::<WirePath>(json).is_err(), "{json}");
        }
    }
}
