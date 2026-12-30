//! A provider that answers from a script.

use std::{
    collections::VecDeque,
    sync::{Arc, Mutex},
    time::Duration,
};

use serde_json::Value;
use tokio::{
    io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader},
    net::{TcpListener, TcpStream},
};

use crate::wire::{Service, Wire};

pub const KEY: &str = "sk-secret";

pub struct Asked {
    pub path: String,
    pub headers: String,
    pub body: Value,
}

pub struct Answer {
    status: u16,
    headers: String,
    body: Vec<u8>,
    /// Says nothing more, but keeps the connection open.
    hangs: bool,
}

/// Events as a stream.
pub fn events(events: &[Value]) -> Answer {
    let body = events
        .iter()
        .map(|event| format!("data: {event}\n\n"))
        .collect::<String>()
        .into();
    Answer {
        status: 200,
        headers: String::new(),
        body,
        hangs: false,
    }
}

pub fn answer(status: u16, headers: &str, body: Value) -> Answer {
    Answer {
        status,
        headers: headers.into(),
        body: body.to_string().into(),
        hangs: false,
    }
}

/// A page of the web.
pub fn page(status: u16, headers: &str, body: &str) -> Answer {
    bytes(status, headers, body.as_bytes())
}

pub fn bytes(status: u16, headers: &str, body: &[u8]) -> Answer {
    Answer {
        status,
        headers: headers.into(),
        body: body.into(),
        hangs: false,
    }
}

impl Answer {
    pub fn hanging(self) -> Self {
        Self {
            hangs: true,
            ..self
        }
    }
}

#[derive(Clone)]
pub struct Fake {
    pub url: String,
    pub asked: Arc<Mutex<Vec<Asked>>>,
    answers: Arc<Mutex<VecDeque<Answer>>>,
}

impl Fake {
    pub async fn new(answers: impl IntoIterator<Item = Answer>) -> Self {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let fake = Self {
            url: format!("http://{}/v1", listener.local_addr().unwrap()),
            asked: Arc::default(),
            answers: Arc::new(Mutex::new(answers.into_iter().collect())),
        };
        let own = fake.clone();
        tokio::spawn(async move {
            while let Ok((stream, _)) = listener.accept().await {
                tokio::spawn(own.clone().serve(stream));
            }
        });
        fake
    }

    pub fn service(&self, id: &str, wire: Wire) -> Service {
        Service {
            id: id.into(),
            wire,
            url: self.url.clone(),
            key: KEY.into(),
        }
    }

    pub fn body(&self, number: usize) -> Value {
        self.asked.lock().unwrap()[number].body.clone()
    }

    async fn serve(self, stream: TcpStream) {
        let mut stream = BufReader::new(stream);
        let mut headers = String::new();
        while !headers.ends_with("\r\n\r\n") {
            if stream.read_line(&mut headers).await.unwrap_or(0) == 0 {
                return;
            }
        }
        let length = headers
            .lines()
            .find_map(|line| {
                line.to_lowercase()
                    .strip_prefix("content-length:")?
                    .trim()
                    .parse()
                    .ok()
            })
            .unwrap_or(0);
        let mut body = vec![0; length];
        stream.read_exact(&mut body).await.unwrap();
        self.asked.lock().unwrap().push(Asked {
            path: headers.split(' ').nth(1).unwrap().into(),
            headers,
            body: serde_json::from_slice(&body).unwrap_or_default(),
        });
        let answer = self.answers.lock().unwrap().pop_front();
        let Some(answer) = answer else { return };
        let head = format!(
            "HTTP/1.1 {} Any\r\nconnection: close\r\n{}\r\n",
            answer.status, answer.headers
        );
        stream.write_all(head.as_bytes()).await.unwrap();
        stream.write_all(&answer.body).await.unwrap();
        stream.flush().await.unwrap();
        if answer.hangs {
            tokio::time::sleep(Duration::from_secs(60)).await;
        }
    }
}
