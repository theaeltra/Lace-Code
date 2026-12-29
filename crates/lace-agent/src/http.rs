//! Requests to a provider, and the stream of events that comes back.

use std::{fmt, time::Duration};

use bytes::{Buf, Bytes, BytesMut};
use http_body_util::{BodyExt, Full};
use hyper::{Method, Request, Response, StatusCode, Uri, body::Incoming, header};
use hyper_rustls::{HttpsConnector, HttpsConnectorBuilder};
use hyper_util::{
    client::legacy::{Client, connect::HttpConnector},
    rt::{TokioExecutor, TokioTimer},
};
use rustls::crypto::ring;
use serde_json::Value;
use tokio::time::timeout;

const CONNECT: Duration = Duration::from_secs(20);
/// A model can think for minutes before it says anything.
const SILENCE: Duration = Duration::from_secs(300);
const MAX_BODY: usize = 16 << 20;
const MAX_EVENT: usize = 32 << 20;

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Reason {
    /// The provider does not accept the key.
    Key,
    /// The conversation does not fit into the model.
    TooLong,
    /// Everything else. The message says what.
    Other,
}

/// What went wrong, in the words of the provider where it gave any.
#[derive(Clone, PartialEq, Eq, Debug)]
pub struct ApiError {
    pub reason: Reason,
    pub message: String,
    pub can_retry: bool,
    pub retry_after: Option<Duration>,
}

impl ApiError {
    pub fn new(message: impl Into<String>) -> Self {
        Self {
            reason: Reason::Other,
            message: message.into(),
            can_retry: false,
            retry_after: None,
        }
    }

    pub fn network(message: impl Into<String>) -> Self {
        Self {
            can_retry: true,
            ..Self::new(message)
        }
    }

    /// Reads an error that came as JSON, in an answer or inside a stream.
    pub fn read(value: &Value) -> Self {
        let value = value.get(0).unwrap_or(value);
        let error = value
            .get("error")
            .filter(|error| !error.is_null())
            .unwrap_or(value);
        let message = error["message"]
            .as_str()
            .or_else(|| error.as_str())
            .map_or_else(|| error.to_string(), str::to_owned);
        let names: Vec<_> = ["type", "code", "status"]
            .iter()
            .filter_map(|name| error[*name].as_str())
            .collect();
        let is = |wanted: &[&str]| names.iter().any(|name| wanted.contains(name));
        let lower = message.to_lowercase();
        let reason = if is(&["authentication_error", "invalid_api_key", "UNAUTHENTICATED"])
            || ["api key not valid", "valid api key"]
                .iter()
                .any(|words| lower.contains(words))
        {
            Reason::Key
        } else if is(&["context_length_exceeded", "request_too_large"])
            || lower.contains("prompt is too long")
            || lower.contains("maximum context length")
            || lower.contains("exceeds the maximum number of tokens")
        {
            Reason::TooLong
        } else {
            Reason::Other
        };
        Self {
            reason,
            can_retry: is(&[
                "overloaded_error",
                "rate_limit_error",
                "rate_limit_exceeded",
                "api_error",
                "server_error",
                "timeout_error",
                "UNAVAILABLE",
                "INTERNAL",
            ]) && !is(&["insufficient_quota"]),
            message,
            retry_after: None,
        }
    }

    fn of_answer(status: StatusCode, headers: &header::HeaderMap, body: &[u8]) -> Self {
        let mut error = match serde_json::from_slice::<Value>(body) {
            Ok(value) if !value.is_null() => Self::read(&value),
            _ => {
                let text: String = String::from_utf8_lossy(body)
                    .trim()
                    .chars()
                    .take(500)
                    .collect();
                // A page of HTML helps nobody.
                Self::new(if text.is_empty() || text.starts_with('<') {
                    status.to_string()
                } else {
                    format!("{status}: {text}")
                })
            }
        };
        match status.as_u16() {
            401 => error.reason = Reason::Key,
            413 => error.reason = Reason::TooLong,
            _ => {}
        }
        let text = |name| headers.get(name).and_then(|value| value.to_str().ok());
        let has_quota = !["insufficient_quota", "billing"]
            .iter()
            .any(|word| String::from_utf8_lossy(body).contains(word));
        error.can_retry = match text("x-should-retry") {
            Some("true") => true,
            Some("false") => false,
            _ => match status.as_u16() {
                429 => has_quota,
                408 | 409 | 500..=599 => true,
                _ => false,
            },
        };
        error.retry_after = text("retry-after")
            .and_then(|value| value.parse().ok())
            .map(Duration::from_secs);
        error
    }
}

impl fmt::Display for ApiError {
    fn fmt(&self, out: &mut fmt::Formatter<'_>) -> fmt::Result {
        out.write_str(&self.message)
    }
}

/// One request. The secret goes into one header and nowhere else.
pub struct Call {
    pub url: String,
    pub headers: Vec<(&'static str, String)>,
    /// Without a body the request is a GET.
    pub body: Option<Value>,
}

#[derive(Clone)]
pub struct Http(Client<HttpsConnector<HttpConnector>, Full<Bytes>>);

impl Http {
    pub fn new() -> Self {
        let mut connector = HttpConnector::new();
        connector.enforce_http(false);
        connector.set_connect_timeout(Some(CONNECT));
        connector.set_nodelay(true);
        // The other providers need a C compiler setup that is hard to get right
        // for Android.
        #[expect(deprecated)]
        let provider = ring::default_provider();
        let connector = HttpsConnectorBuilder::new()
            .with_provider_and_webpki_roots(provider)
            .expect("ring supports the default versions of TLS")
            .https_or_http()
            .enable_all_versions()
            .wrap_connector(connector);
        Self(
            Client::builder(TokioExecutor::new())
                .pool_timer(TokioTimer::new())
                .pool_idle_timeout(Duration::from_secs(60))
                .build(connector),
        )
    }

    pub async fn json(&self, call: Call) -> Result<Value, ApiError> {
        let mut answer = self.send(call).await?;
        let body = read_all(&mut answer).await?;
        serde_json::from_slice(&body)
            .map_err(|_| ApiError::new("the answer of the service is not JSON"))
    }

    pub async fn events(&self, call: Call) -> Result<Events, ApiError> {
        Ok(Events {
            answer: self.send(call).await?,
            lines: Lines::default(),
        })
    }

    async fn send(&self, call: Call) -> Result<Response<Incoming>, ApiError> {
        let uri = check(&call.url)?;
        let mut request = Request::builder()
            .uri(uri)
            .method(if call.body.is_some() {
                Method::POST
            } else {
                Method::GET
            })
            .header(header::USER_AGENT, "lace-code")
            .header(header::CONTENT_TYPE, "application/json");
        for (name, value) in &call.headers {
            let mut value = header::HeaderValue::from_str(value)
                .map_err(|_| ApiError::new("the key contains characters that no key has"))?;
            value.set_sensitive(true);
            request = request.header(*name, value);
        }
        let body = call.body.map(|body| body.to_string()).unwrap_or_default();
        let request = request
            .body(Full::new(Bytes::from(body)))
            .map_err(|error| ApiError::new(error.to_string()))?;
        let mut answer = timeout(SILENCE, self.0.request(request))
            .await
            .map_err(|_| ApiError::network("the service did not answer"))?
            .map_err(|error| ApiError::network(causes(&error)))?;
        if answer.status().is_success() {
            return Ok(answer);
        }
        let body = read_all(&mut answer).await.unwrap_or_default();
        Err(ApiError::of_answer(
            answer.status(),
            answer.headers(),
            &body,
        ))
    }
}

impl Default for Http {
    fn default() -> Self {
        Self::new()
    }
}

/// Without encryption the key would be readable on the way, so only a service
/// on this phone may do without.
fn check(url: &str) -> Result<Uri, ApiError> {
    let uri: Uri = url
        .parse()
        .map_err(|_| ApiError::new(format!("{url} is not an address")))?;
    let host = uri.host().unwrap_or_default();
    match uri.scheme_str() {
        Some("https") if !host.is_empty() => Ok(uri),
        Some("http") if ["127.0.0.1", "localhost", "[::1]"].contains(&host) => Ok(uri),
        _ => Err(ApiError::new(format!(
            "{url} must start with https://. Only a service on this phone can use http://."
        ))),
    }
}

async fn read_all(answer: &mut Response<Incoming>) -> Result<Vec<u8>, ApiError> {
    let mut body = Vec::new();
    while let Some(part) = next_part(answer).await? {
        body.extend_from_slice(&part);
        if body.len() > MAX_BODY {
            return Err(ApiError::new("the answer of the service is too long"));
        }
    }
    Ok(body)
}

async fn next_part(answer: &mut Response<Incoming>) -> Result<Option<Bytes>, ApiError> {
    loop {
        let frame = timeout(SILENCE, answer.body_mut().frame())
            .await
            .map_err(|_| ApiError::network("the service stopped answering"))?;
        match frame {
            None => return Ok(None),
            Some(Err(error)) => return Err(ApiError::network(causes(&error))),
            Some(Ok(frame)) => {
                if let Ok(part) = frame.into_data() {
                    return Ok(Some(part));
                }
            }
        }
    }
}

/// The outer error often says only "client error".
fn causes(error: &dyn std::error::Error) -> String {
    let mut text = error.to_string();
    let mut cause = error.source();
    while let Some(error) = cause {
        text = format!("{text}: {error}");
        cause = error.source();
    }
    text
}

pub struct Events {
    answer: Response<Incoming>,
    lines: Lines,
}

impl Events {
    /// The next event, or `None` when the service closed the stream.
    pub async fn next(&mut self) -> Result<Option<Value>, ApiError> {
        loop {
            if let Some(event) = self.lines.next()? {
                return Ok(Some(event));
            }
            match next_part(&mut self.answer).await? {
                Some(part) => self.lines.add(&part),
                None => return self.lines.end(),
            }
        }
    }
}

/// Server-sent events. Only their data matters, since every provider repeats
/// the name of the event inside.
#[derive(Default)]
struct Lines {
    rest: BytesMut,
    /// How much of `rest` has no line end.
    seen: usize,
    data: String,
}

impl Lines {
    fn add(&mut self, part: &[u8]) {
        self.rest.extend_from_slice(part);
    }

    fn next(&mut self) -> Result<Option<Value>, ApiError> {
        while let Some(end) = self.rest[self.seen..]
            .iter()
            .position(|byte| *byte == b'\n')
        {
            let line = self.rest.split_to(self.seen + end);
            self.rest.advance(1);
            self.seen = 0;
            let line = line.strip_suffix(b"\r").unwrap_or(&line);
            if line.is_empty() {
                if let Some(event) = self.take()? {
                    return Ok(Some(event));
                }
            } else {
                self.line(line);
            }
        }
        self.seen = self.rest.len();
        if self.seen + self.data.len() > MAX_EVENT {
            return Err(ApiError::new("the answer of the service is too long"));
        }
        Ok(None)
    }

    fn end(&mut self) -> Result<Option<Value>, ApiError> {
        let line = self.rest.split();
        self.seen = 0;
        self.line(&line);
        self.take()
    }

    fn line(&mut self, line: &[u8]) {
        if let Some(data) = line.strip_prefix(b"data:") {
            if !self.data.is_empty() {
                self.data.push('\n');
            }
            let data = data.strip_prefix(b" ").unwrap_or(data);
            self.data.push_str(&String::from_utf8_lossy(data));
        }
    }

    fn take(&mut self) -> Result<Option<Value>, ApiError> {
        let data = std::mem::take(&mut self.data);
        if data.is_empty() || data.trim() == "[DONE]" {
            return Ok(None);
        }
        serde_json::from_str(&data)
            .map(Some)
            .map_err(|_| ApiError::network("the service sent an event that is not JSON"))
    }
}

#[cfg(test)]
mod tests {
    use serde_json::json;

    use super::*;

    #[test]
    fn events_arrive_in_any_pieces() {
        let stream = "event: a\r\ndata: {\"n\":1}\r\n\r\n: ping\n\ndata: {\"t\":\ndata: \"é\"}\n\ndata: [DONE]\n\ndata: {\"n\":3}";
        for size in 1..stream.len() {
            let mut lines = Lines::default();
            let mut events = Vec::new();
            for part in stream.as_bytes().chunks(size) {
                lines.add(part);
                while let Some(event) = lines.next().unwrap() {
                    events.push(event);
                }
            }
            events.extend(lines.end().unwrap());
            assert_eq!(
                events,
                [json!({"n": 1}), json!({"t": "é"}), json!({"n": 3})]
            );
        }
    }

    #[test]
    fn a_key_is_only_sent_encrypted() {
        assert!(check("https://api.example.com/v1").is_ok());
        assert!(check("http://127.0.0.1:8080/v1").is_ok());
        assert!(check("http://localhost/v1").is_ok());
        assert!(check("http://192.168.1.4/v1").is_err());
        assert!(check("http://localhost.example.com/v1").is_err());
        assert!(check("http://localhost@example.com/v1").is_err());
        assert!(check("ftp://example.com").is_err());
        assert!(check("example.com/v1").is_err());
    }

    #[test]
    fn errors_say_whether_trying_again_helps() {
        let read = |status: u16, body: Value| {
            ApiError::of_answer(
                StatusCode::from_u16(status).unwrap(),
                &header::HeaderMap::new(),
                body.to_string().as_bytes(),
            )
        };
        let busy = read(
            529,
            json!({"type": "error", "error": {"type": "overloaded_error", "message": "Overloaded"}}),
        );
        assert!(busy.can_retry && busy.message == "Overloaded");
        let key = read(
            401,
            json!({"error": {"message": "wrong", "code": "invalid_api_key"}}),
        );
        assert!(!key.can_retry && key.reason == Reason::Key);
        let gemini = read(
            400,
            json!([{"error": {"code": 400, "message": "API key not valid.", "status": "INVALID_ARGUMENT"}}]),
        );
        assert_eq!(gemini.reason, Reason::Key);
        assert!(
            !read(
                429,
                json!({"error": {"message": "no money", "code": "insufficient_quota"}})
            )
            .can_retry
        );
        assert!(read(429, json!({"error": {"message": "slow down"}})).can_retry);
        let long = read(
            400,
            json!({"error": {"type": "invalid_request_error", "message": "prompt is too long: 9 > 8"}}),
        );
        assert_eq!(long.reason, Reason::TooLong);
        assert!(
            ApiError::read(&json!({"error": {"type": "overloaded_error", "message": "x"}}))
                .can_retry
        );
    }
}
