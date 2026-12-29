//! A language server for the tests. The method says what it does.

use std::io::{BufRead, Read, Write, stdin, stdout};
use std::process::{Command, exit};

use serde_json::{Value, json};

fn frame(message: &str) -> String {
    format!("Content-Length: {}\r\n\r\n{message}", message.len())
}

fn send(text: &str) {
    let mut out = stdout().lock();
    out.write_all(text.as_bytes()).unwrap();
    out.flush().unwrap();
}

fn read() -> Option<Value> {
    let mut input = stdin().lock();
    let mut length = 0;
    loop {
        let mut line = String::new();
        if input.read_line(&mut line).unwrap() == 0 {
            return None;
        }
        if line == "\r\n" {
            break;
        }
        if let Some(value) = line.strip_prefix("Content-Length: ") {
            length = value.trim().parse().unwrap();
        }
    }
    let mut message = vec![0; length];
    input.read_exact(&mut message).unwrap();
    Some(serde_json::from_slice(&message).unwrap())
}

fn main() {
    while let Some(message) = read() {
        let answer = |result: Value| {
            json!({"jsonrpc": "2.0", "id": message["id"], "result": result}).to_string()
        };
        match message["method"].as_str().unwrap() {
            "echo" => send(&frame(&answer(message["params"].clone()))),
            "split" => {
                let pretty = "{\n  \"id\": 1,\r\n  \"result\": \"a\\nb\"\n}";
                let other = answer(json!("é"));
                let text = format!(
                    "content-length: {}\r\nContent-Type: x; charset=utf-8\r\n\r\n{pretty}{}",
                    pretty.len(),
                    frame(&other)
                );
                let (start, end) = text.split_at(10);
                send(start);
                std::thread::sleep(std::time::Duration::from_millis(50));
                send(end);
            }
            "large" => send(&frame(&answer(json!("x".repeat(1_000_000))))),
            "noise" => send("Debugger listening\n"),
            "crash" => {
                eprintln!("out of memory");
                exit(3);
            }
            "deaf" => {
                // SAFETY: ignoring a signal installs no handler.
                unsafe { libc::signal(libc::SIGTERM, libc::SIG_IGN) };
                let mut helper = Command::new("sleep").arg("1000").spawn().unwrap();
                send(&frame(&answer(json!([std::process::id(), helper.id()]))));
                let _ = helper.wait();
            }
            "exit" => exit(0),
            _ => {}
        }
    }
    // Stays when its input ends, as some servers do.
    std::thread::sleep(std::time::Duration::from_secs(1000));
}
