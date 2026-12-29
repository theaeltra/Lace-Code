//! Terminals of the real host, with a real shell.

mod phone;

use std::future::Future;
use std::time::Duration;

use lace_client::{Connection, Launch};
use lace_link::{Exchange, Output, Pending, Sender};
use lace_proto::{
    Empty, ErrorCode, Expected, FsWrite, FsWriteParams, FsWriteResult, HostInfo, HostPing,
    HostShutdown, Method, PtyAttach, PtyAttachParams, PtyAttachResult, PtyClose, PtyEntry, PtyExit,
    PtyHeader, PtyList, PtyOpen, PtyOpenParams, PtyParams, PtyResize, PtyResizeParams,
};
use phone::{Phone, TIMEOUT};
use tokio::process::Child;
use tokio::time::{sleep, timeout};

async fn in_time<T>(work: impl Future<Output = T>) -> T {
    timeout(TIMEOUT, work).await.expect("took too long")
}

async fn open(phone: &Phone, connection: &Connection) -> String {
    let params = PtyOpenParams {
        folder: phone.home.path().to_owned().into(),
        rows: 24,
        columns: 80,
    };
    let opened = connection.link.call::<PtyOpen>(&params).await;
    opened.unwrap().id
}

struct Screen {
    keys: Sender,
    output: Output,
    answer: Pending,
    header: PtyHeader,
    bytes: Vec<u8>,
}

impl Screen {
    async fn attach(connection: &Connection, id: &str, offset: Option<u64>) -> Self {
        let params = PtyAttachParams {
            id: id.into(),
            offset,
        };
        let params = serde_json::to_value(params).unwrap();
        let Exchange {
            input,
            mut output,
            answer,
        } = connection.link.open(PtyAttach::NAME, params).unwrap();
        let mut bytes = in_time(output.next()).await.unwrap();
        let rest = bytes.split_off(PtyHeader::LEN);
        Self {
            keys: input,
            output,
            answer,
            header: PtyHeader::decode(bytes.try_into().unwrap()),
            bytes: rest,
        }
    }

    async fn keys(&self, text: &str) {
        self.keys.send(text.as_bytes()).await.unwrap();
    }

    fn end(&self) -> u64 {
        self.header.start + self.bytes.len() as u64
    }

    async fn more(&mut self) -> bool {
        let bytes = in_time(self.output.next()).await;
        self.bytes.extend(bytes.as_deref().unwrap_or_default());
        bytes.is_some()
    }

    /// Commands print something that is not in the typed line itself, because
    /// that one is on the screen, too.
    async fn wait_for(&mut self, text: &str) {
        while !String::from_utf8_lossy(&self.bytes).contains(text) {
            let seen = String::from_utf8_lossy(&self.bytes).into_owned();
            assert!(self.more().await, "ended without {text:?}: {seen:?}");
        }
    }

    async fn result(mut self) -> PtyAttachResult {
        while self.more().await {}
        let answer = in_time(self.answer.wait()).await.unwrap();
        serde_json::from_value(answer).unwrap()
    }
}

async fn list(connection: &Connection) -> Vec<PtyEntry> {
    let list = connection.link.call::<PtyList>(&Empty {}).await;
    list.unwrap().terminals
}

async fn close(connection: &Connection, id: &str) -> Result<Empty, ErrorCode> {
    let params = PtyParams { id: id.into() };
    let closed = in_time(connection.link.call::<PtyClose>(&params)).await;
    closed.map_err(|error| error.code)
}

fn is_running(pid: u32) -> bool {
    // A zombie has ended, too.
    std::fs::read_to_string(format!("/proc/{pid}/stat"))
        .is_ok_and(|stat| !stat.rsplit(')').next().unwrap().starts_with(" Z"))
}

async fn wait_until(what: &str, mut check: impl FnMut() -> bool) {
    for _ in 0..200 {
        if check() {
            return;
        }
        sleep(Duration::from_millis(50)).await;
    }
    panic!("{what} did not happen");
}

async fn ended(mut child: Child) {
    in_time(child.wait()).await.unwrap();
}

/// Starts a program that notes its process number, and returns that.
async fn start_noted(phone: &Phone, screen: &Screen, name: &str, command: &str) -> u32 {
    let path = phone.at(name);
    screen
        .keys(&format!("sh -c 'echo $$ > {name}; {command}'\r"))
        .await;
    let read = || {
        let text = std::fs::read_to_string(&path).ok()?;
        text.trim().parse().ok()
    };
    wait_until("the start", || read().is_some()).await;
    read().unwrap()
}

#[tokio::test(flavor = "multi_thread")]
async fn a_shell_runs_in_the_folder_with_the_size() {
    let phone = Phone::new();
    let (connection, _child) = phone.start().await;
    let id = open(&phone, &connection).await;
    let mut screen = Screen::attach(&connection, &id, None).await;
    assert_eq!((screen.header.start, screen.header.seen), (0, 0));

    screen
        .keys("echo size $(stty size) $TERM $COLORTERM; echo in $(basename $PWD)\r")
        .await;
    screen.wait_for("size 24 80 xterm-256color truecolor").await;
    let folder = phone.home.path().file_name().unwrap().to_str().unwrap();
    screen.wait_for(&format!("in {folder}")).await;

    let params = PtyResizeParams {
        id,
        rows: 40,
        columns: 50,
    };
    connection.link.call::<PtyResize>(&params).await.unwrap();
    screen.keys("echo now $(stty size)\r").await;
    screen.wait_for("now 40 50").await;
}

#[tokio::test(flavor = "multi_thread")]
async fn control_c_stops_a_program_and_the_list_names_it() {
    let phone = Phone::new();
    let (connection, _child) = phone.start().await;
    let id = open(&phone, &connection).await;
    let mut screen = Screen::attach(&connection, &id, None).await;
    screen.keys("echo rea''dy\r").await;
    screen.wait_for("ready").await;
    assert!(!list(&connection).await[0].busy);

    std::fs::create_dir(phone.at("inner")).unwrap();
    screen.keys("cd inner && exec 3>&1; sleep 600\r").await;
    let mut entry = list(&connection).await.remove(0);
    for _ in 0..200 {
        if entry.process.as_deref() == Some("sleep") {
            break;
        }
        sleep(Duration::from_millis(50)).await;
        entry = list(&connection).await.remove(0);
    }
    assert_eq!(entry.id, id);
    assert_eq!(entry.process.as_deref(), Some("sleep"));
    assert!(entry.busy);
    assert_eq!(entry.exit, None);
    let directory = entry.directory.unwrap();
    assert_eq!(directory.as_path().file_name().unwrap(), "inner");

    screen.keys("\u{3}").await;
    screen.keys("echo st''opped\r").await;
    screen.wait_for("stopped").await;
}

#[tokio::test(flavor = "multi_thread")]
async fn a_program_goes_on_without_an_app_and_nothing_is_lost() {
    let phone = Phone::new();
    let (connection, _child) = phone.start().await;
    let id = open(&phone, &connection).await;
    let mut screen = Screen::attach(&connection, &id, None).await;
    screen
        .keys("echo be''fore; while [ ! -e go ]; do sleep 0.1; done; echo af''ter; touch done\r")
        .await;
    screen.wait_for("before").await;
    let end = screen.end();
    drop(screen);
    drop(connection);

    std::fs::write(phone.at("go"), "").unwrap();
    wait_until("the end", || phone.at("done").exists()).await;

    let (connection, _child) = phone.start().await;
    assert_eq!(list(&connection).await.len(), 1);
    let mut screen = Screen::attach(&connection, &id, Some(end)).await;
    assert_eq!(screen.header.start, end);
    assert!(screen.header.seen >= end);
    screen.wait_for("after").await;
    assert!(!String::from_utf8_lossy(&screen.bytes).contains("before"));

    // Everything again, for an app that has nothing any more.
    let mut again = Screen::attach(&connection, &id, None).await;
    assert_eq!(again.header.start, 0);
    again.wait_for("after").await;
    assert!(String::from_utf8_lossy(&again.bytes).contains("before"));
}

#[tokio::test(flavor = "multi_thread")]
async fn the_app_learns_how_much_was_lost() {
    let phone = Phone::new();
    let (connection, _child) = phone.start().await;
    let id = open(&phone, &connection).await;
    let mut screen = Screen::attach(&connection, &id, None).await;
    screen
        .keys("echo st''art; sleep 0.5; head -c 3000000 /dev/zero | tr '\\0' x; echo e''nd; touch done\r")
        .await;
    screen.wait_for("start").await;
    drop(screen);
    wait_until("the end", || phone.at("done").exists()).await;
    let mut screen = Screen::attach(&connection, &id, Some(10)).await;
    assert!(screen.header.start > 1_900_000, "{:?}", screen.header);
    screen.wait_for("end").await;
    assert!(screen.bytes.len() >= 1024 * 1024);
}

#[tokio::test(flavor = "multi_thread")]
async fn endless_output_does_not_stop_anything_else() {
    let phone = Phone::new();
    let (connection, _child) = phone.start().await;
    let id = open(&phone, &connection).await;
    let mut screen = Screen::attach(&connection, &id, None).await;
    screen.keys("yes\r").await;
    while screen.bytes.len() < 2_000_000 {
        assert!(screen.more().await);
    }
    // Nobody takes the output now, and the connection still works.
    let params = FsWriteParams {
        path: phone.at("file").into(),
        expected: Expected::Absent,
        direct: false,
    };
    let params = serde_json::to_value(params).unwrap();
    let exchange = connection.link.open(FsWrite::NAME, params).unwrap();
    exchange.input.send(&vec![b'x'; 600_000]).await.unwrap();
    exchange.input.finish();
    let saved = in_time(exchange.answer.wait()).await.unwrap();
    let _: FsWriteResult = serde_json::from_value(saved).unwrap();
    assert_eq!(std::fs::read(phone.at("file")).unwrap().len(), 600_000);

    screen.keys("\u{3}").await;
    screen.keys("echo q''uiet\r").await;
    screen.wait_for("quiet").await;
}

#[tokio::test(flavor = "multi_thread")]
async fn an_app_that_takes_nothing_does_not_hold_up_the_program() {
    let phone = Phone::new();
    let (connection, _child) = phone.start().await;
    let id = open(&phone, &connection).await;
    let screen = Screen::attach(&connection, &id, None).await;
    screen
        .keys("head -c 3000000 /dev/zero | tr '\\0' x; touch done\r")
        .await;
    wait_until("the end", || phone.at("done").exists()).await;
    assert_eq!(screen.result().await, PtyAttachResult::Behind);
}

#[tokio::test(flavor = "multi_thread")]
async fn the_newest_app_gets_the_terminal() {
    let phone = Phone::new();
    let (connection, _child) = phone.start().await;
    let id = open(&phone, &connection).await;
    let old = Screen::attach(&connection, &id, None).await;
    let mut new = Screen::attach(&connection, &id, None).await;
    assert_eq!(old.result().await, PtyAttachResult::Replaced);
    new.keys("echo n''ew\r").await;
    new.wait_for("new").await;
}

#[tokio::test(flavor = "multi_thread")]
async fn the_end_of_a_shell_is_reported() {
    let phone = Phone::new();
    let (connection, _child) = phone.start().await;
    for (command, exit) in [
        (
            "exit 7\r",
            PtyExit {
                code: Some(7),
                signal: None,
            },
        ),
        (
            "kill -9 $$\r",
            PtyExit {
                code: None,
                signal: Some(9),
            },
        ),
    ] {
        let id = open(&phone, &connection).await;
        let screen = Screen::attach(&connection, &id, None).await;
        screen.keys(command).await;
        assert_eq!(screen.result().await, PtyAttachResult::Exited(exit));

        // It stays until the user closes it.
        let entry = list(&connection).await.remove(0);
        assert_eq!((entry.exit, entry.busy), (Some(exit), false));
        let again = Screen::attach(&connection, &id, None).await;
        assert_eq!(again.result().await, PtyAttachResult::Exited(exit));
        close(&connection, &id).await.unwrap();
        assert_eq!(list(&connection).await, []);
        assert_eq!(close(&connection, &id).await, Err(ErrorCode::NotFound));
    }
}

#[tokio::test(flavor = "multi_thread")]
async fn closing_ends_even_programs_that_ignore_it() {
    let phone = Phone::new();
    let (connection, _child) = phone.start().await;
    let id = open(&phone, &connection).await;
    let screen = Screen::attach(&connection, &id, None).await;
    let command = "trap \"\" HUP TERM; while :; do sleep 1; done";
    let pid = start_noted(&phone, &screen, "stubborn", command).await;
    assert!(is_running(pid));
    close(&connection, &id).await.unwrap();
    wait_until("the end", || !is_running(pid)).await;
    assert_eq!(list(&connection).await, []);
}

#[tokio::test(flavor = "multi_thread")]
async fn a_folder_that_is_missing_is_reported() {
    let phone = Phone::new();
    let (connection, _child) = phone.start().await;
    std::fs::write(phone.at("file"), "").unwrap();
    for (name, code) in [
        ("missing", ErrorCode::NotFound),
        ("file", ErrorCode::NotADirectory),
    ] {
        let params = PtyOpenParams {
            folder: phone.at(name).into(),
            rows: 24,
            columns: 80,
        };
        let opened = connection.link.call::<PtyOpen>(&params).await;
        assert_eq!(opened.unwrap_err().code, code);
    }
    assert_eq!(list(&connection).await, []);
}

#[tokio::test(flavor = "multi_thread")]
async fn the_host_stays_as_long_as_a_terminal_runs() {
    let phone = Phone::new();
    let launch = Launch::bind(phone.host.clone()).await.unwrap();
    let mut child = phone.run_script_with(&launch.script(), "300").await;
    let connection = launch.accept(TIMEOUT).await.unwrap();
    let id = open(&phone, &connection).await;
    let mut screen = Screen::attach(&connection, &id, None).await;
    screen
        .keys("echo st''art; while [ ! -e go ]; do sleep 0.1; done; exit\r")
        .await;
    screen.wait_for("start").await;
    drop(screen);
    drop(connection);
    sleep(Duration::from_millis(1500)).await;
    assert!(child.try_wait().unwrap().is_none());
    std::fs::write(phone.at("go"), "").unwrap();
    ended(child).await;
}

#[tokio::test(flavor = "multi_thread")]
async fn shutting_down_ends_the_programs() {
    let phone = Phone::new();
    let (connection, child) = phone.start().await;
    let id = open(&phone, &connection).await;
    let screen = Screen::attach(&connection, &id, None).await;
    let pid = start_noted(&phone, &screen, "pid", "sleep 600; true").await;
    connection.link.call::<HostPing>(&Empty {}).await.unwrap();
    let _ = connection.link.call::<HostShutdown>(&Empty {}).await;
    ended(child).await;
    wait_until("the end", || !is_running(pid)).await;
}

/// This is how the app replaces a host that is older than itself.
#[tokio::test(flavor = "multi_thread")]
async fn a_host_with_terminals_is_replaced_after_a_shutdown() {
    let phone = Phone::new();
    let (connection, child) = phone.start().await;
    let old = connection.link.call::<HostInfo>(&Empty {}).await.unwrap();
    open(&phone, &connection).await;
    let _ = connection.link.call::<HostShutdown>(&Empty {}).await;
    in_time(connection.link.closed()).await;

    let (next, _child) = phone.start().await;
    let new = next.link.call::<HostInfo>(&Empty {}).await.unwrap();
    assert_ne!(old.pid, new.pid);
    assert!(list(&next).await.is_empty());
    ended(child).await;
}
