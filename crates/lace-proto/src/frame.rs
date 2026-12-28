//! `u32 length | u8 kind | u32 stream id | payload`, little endian. The length
//! covers the payload only.

pub const HEADER_LEN: usize = 9;
pub const MAX_PAYLOAD: usize = 64 * 1024;

/// Largest JSON message after joining its frames.
pub const MAX_MESSAGE: usize = 16 * 1024 * 1024;

/// Set on every frame of a message except the last.
const MORE: u8 = 0x80;

#[derive(Clone, Copy, PartialEq, Eq, Hash, Debug)]
#[repr(u8)]
pub enum Kind {
    Request = 1,
    Response = 2,
    Event = 3,
    Cancel = 4,
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub struct Header {
    pub len: usize,
    pub kind: Kind,
    pub more: bool,
    pub stream: u32,
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum HeaderError {
    TooLong,
    UnknownKind,
}

impl Header {
    pub fn encode(self) -> [u8; HEADER_LEN] {
        let mut out = [0; HEADER_LEN];
        out[..4].copy_from_slice(&(self.len as u32).to_le_bytes());
        out[4] = self.kind as u8 | if self.more { MORE } else { 0 };
        out[5..].copy_from_slice(&self.stream.to_le_bytes());
        out
    }

    pub fn decode(bytes: [u8; HEADER_LEN]) -> Result<Self, HeaderError> {
        let [l0, l1, l2, l3, kind, s0, s1, s2, s3] = bytes;
        let len = u32::from_le_bytes([l0, l1, l2, l3]) as usize;
        if len > MAX_PAYLOAD {
            return Err(HeaderError::TooLong);
        }
        let more = kind & MORE != 0;
        let kind = match kind & !MORE {
            1 => Kind::Request,
            2 => Kind::Response,
            3 => Kind::Event,
            4 => Kind::Cancel,
            _ => return Err(HeaderError::UnknownKind),
        };
        Ok(Self {
            len,
            kind,
            more,
            stream: u32::from_le_bytes([s0, s1, s2, s3]),
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn header_round_trips() {
        for kind in [Kind::Request, Kind::Response, Kind::Event, Kind::Cancel] {
            for more in [false, true] {
                let header = Header {
                    len: MAX_PAYLOAD,
                    kind,
                    more,
                    stream: 0xdead_beef,
                };
                assert_eq!(Header::decode(header.encode()), Ok(header));
            }
        }
    }

    #[test]
    fn bad_headers_are_rejected() {
        let good = Header {
            len: 0,
            kind: Kind::Event,
            more: false,
            stream: 0,
        }
        .encode();
        let mut long = good;
        long[..4].copy_from_slice(&(MAX_PAYLOAD as u32 + 1).to_le_bytes());
        assert_eq!(Header::decode(long), Err(HeaderError::TooLong));
        let mut unknown = good;
        unknown[4] = 0x7f;
        assert_eq!(Header::decode(unknown), Err(HeaderError::UnknownKind));
    }
}
