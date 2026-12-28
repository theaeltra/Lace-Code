//! Mutual authentication. Both sides prove they know the secret before either
//! sends anything else. Each step is one line of text.

use std::fmt;

use hmac::{Hmac, KeyInit, Mac};
use sha2::Sha256;

use crate::hex;

/// Longest handshake line, including the newline.
pub const MAX_LINE: usize = 256;

pub type Nonce = [u8; 32];

pub fn random() -> [u8; 32] {
    let mut bytes = [0; 32];
    getrandom::fill(&mut bytes).expect("the system random source is available");
    bytes
}

/// A random value that proves who is calling. Never logged.
#[derive(Clone)]
pub struct Secret([u8; 32]);

impl Secret {
    pub fn generate() -> Self {
        Self(random())
    }

    pub fn from_hex(text: &str) -> Option<Self> {
        hex::decode_32(text).map(Self)
    }

    pub fn to_hex(&self) -> String {
        hex::encode(&self.0)
    }

    /// Compares in constant time.
    pub fn matches(&self, other: &Self) -> bool {
        let tag = |secret: &Self| {
            let mut mac = keyed(self);
            mac.update(&secret.0);
            mac
        };
        tag(self)
            .verify(&tag(other).finalize().into_bytes())
            .is_ok()
    }
}

impl fmt::Debug for Secret {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("Secret(..)")
    }
}

fn keyed(secret: &Secret) -> Hmac<Sha256> {
    Hmac::new_from_slice(&secret.0).expect("HMAC accepts any key length")
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Side {
    App,
    Host,
}

/// The values both sides sign.
#[derive(Clone, Copy, Debug)]
pub struct Challenge {
    pub version: u32,
    pub host_nonce: Nonce,
    pub app_nonce: Nonce,
}

impl Challenge {
    fn mac(&self, secret: &Secret, side: Side) -> Hmac<Sha256> {
        let mut mac = keyed(secret);
        mac.update(match side {
            Side::App => b"lace-app",
            Side::Host => b"lace-host",
        });
        mac.update(&self.version.to_le_bytes());
        mac.update(&self.host_nonce);
        mac.update(&self.app_nonce);
        mac
    }

    pub fn sign(&self, secret: &Secret, side: Side) -> [u8; 32] {
        self.mac(secret, side).finalize().into_bytes().into()
    }

    /// Compares in constant time.
    pub fn verify(&self, secret: &Secret, side: Side, proof: &[u8; 32]) -> bool {
        self.mac(secret, side).verify_slice(proof).is_ok()
    }
}

/// The first line on a connection to the app.
#[derive(Debug)]
pub enum Hello {
    Host { version: u32, nonce: Nonce },
    Boot { token: Secret },
}

impl Hello {
    pub fn parse(line: &str) -> Option<Self> {
        let mut words = line.split(' ');
        let hello = match words.next()? {
            "HOST" => Self::Host {
                version: words.next()?.parse().ok()?,
                nonce: hex::decode_32(words.next()?)?,
            },
            "BOOT" => Self::Boot {
                token: Secret::from_hex(words.next()?)?,
            },
            _ => return None,
        };
        words.next().is_none().then_some(hello)
    }

    pub fn to_line(&self) -> String {
        match self {
            Self::Host { version, nonce } => format!("HOST {version} {}\n", hex::encode(nonce)),
            Self::Boot { token } => format!("BOOT {}\n", token.to_hex()),
        }
    }
}

/// The app's answer to [`Hello::Host`].
pub struct AppProof {
    pub nonce: Nonce,
    pub proof: [u8; 32],
}

impl AppProof {
    pub fn parse(line: &str) -> Option<Self> {
        let (nonce, proof) = line.strip_prefix("APP ")?.split_once(' ')?;
        Some(Self {
            nonce: hex::decode_32(nonce)?,
            proof: hex::decode_32(proof)?,
        })
    }

    pub fn to_line(&self) -> String {
        format!(
            "APP {} {}\n",
            hex::encode(&self.nonce),
            hex::encode(&self.proof)
        )
    }
}

/// The host's answer to [`AppProof`]. Frames follow it.
pub struct HostProof(pub [u8; 32]);

impl HostProof {
    pub fn parse(line: &str) -> Option<Self> {
        hex::decode_32(line.strip_prefix("OK ")?).map(Self)
    }

    pub fn to_line(&self) -> String {
        format!("OK {}\n", hex::encode(&self.0))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn challenge() -> Challenge {
        Challenge {
            version: 1,
            host_nonce: random(),
            app_nonce: random(),
        }
    }

    #[test]
    fn proof_works_only_for_its_side_secret_and_challenge() {
        let secret = Secret::generate();
        let first = challenge();
        let proof = first.sign(&secret, Side::App);
        assert!(first.verify(&secret, Side::App, &proof));
        assert!(!first.verify(&secret, Side::Host, &proof), "reflected");
        assert!(!first.verify(&Secret::generate(), Side::App, &proof));
        assert!(!challenge().verify(&secret, Side::App, &proof), "replayed");
        assert!(
            !Challenge {
                version: 2,
                ..first
            }
            .verify(&secret, Side::App, &proof)
        );
    }

    #[test]
    fn lines_round_trip() {
        let nonce = random();
        let line = Hello::Host { version: 7, nonce }.to_line();
        assert!(line.len() <= MAX_LINE);
        assert!(matches!(
            Hello::parse(line.trim_end()),
            Some(Hello::Host { version: 7, nonce: n }) if n == nonce
        ));

        let token = Secret::generate();
        let line = Hello::Boot {
            token: token.clone(),
        }
        .to_line();
        assert!(matches!(
            Hello::parse(line.trim_end()),
            Some(Hello::Boot { token: t }) if t.matches(&token)
        ));

        let line = AppProof {
            nonce,
            proof: [9; 32],
        }
        .to_line();
        assert!(line.len() <= MAX_LINE);
        let parsed = AppProof::parse(line.trim_end()).unwrap();
        assert_eq!((parsed.nonce, parsed.proof), (nonce, [9; 32]));

        let line = HostProof([3; 32]).to_line();
        assert_eq!(HostProof::parse(line.trim_end()).unwrap().0, [3; 32]);
    }

    #[test]
    fn bad_lines_are_rejected() {
        let hex = "ab".repeat(32);
        for line in [
            String::new(),
            "HOST".into(),
            "HOST 1".into(),
            format!("HOST x {hex}"),
            format!("HOST 1 {hex} extra"),
            format!("HOST 1 {}", &hex[2..]),
            format!("BOOT {}g", &hex[1..]),
            format!("BOOT {}é", &hex[2..]),
            "GET / HTTP/1.1".into(),
        ] {
            assert!(Hello::parse(&line).is_none(), "{line}");
        }
    }

    #[test]
    fn secrets_do_not_show_in_debug_output() {
        let secret = Secret::generate();
        assert!(
            !format!(
                "{:?}",
                Hello::Boot {
                    token: secret.clone()
                }
            )
            .contains(&secret.to_hex())
        );
    }
}
