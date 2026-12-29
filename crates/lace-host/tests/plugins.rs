//! Installing, linking, and removing extensions with a program, and running
//! one with the program that the host brings.

mod phone;

use std::fs::{self, File};
use std::io::{Cursor, Write};
use std::path::{Path, PathBuf};
use std::process::Command;

use lace_client::Connection;
use lace_proto::{
    Empty, ErrorCode, LspRun, LspRunParams, Method, PathParams, PluginClone, PluginCloneParams,
    PluginEntry, PluginInstall, PluginLink, PluginList, PluginListResult, PluginRemove,
    PluginRemoveParams, RpcError,
};
use phone::{Phone, TIMEOUT};
use serde_json::{Value, from_value, json, to_value};
use tokio::process::Child;
use tokio::time::timeout;
use zip::ZipWriter;
use zip::write::SimpleFileOptions;

struct Setup {
    phone: Phone,
    connection: Connection,
    _host: Child,
}

impl Setup {
    async fn new() -> Self {
        let phone = Phone::new();
        let (connection, host) = phone.start().await;
        Self {
            phone,
            connection,
            _host: host,
        }
    }

    async fn call<M: Method>(&self, params: M::Params) -> Result<M::Output, RpcError> {
        self.connection.link.call::<M>(&params).await
    }

    async fn install(&self, archive: Vec<u8>) -> Result<PluginEntry, RpcError> {
        let exchange = self
            .connection
            .link
            .open(PluginInstall::NAME, json!({}))
            .unwrap();
        for part in archive.chunks(1000) {
            if exchange.input.send(part).await.is_err() {
                break;
            }
        }
        exchange.input.finish();
        Ok(from_value(exchange.answer.wait().await?).unwrap())
    }

    async fn list(&self) -> PluginListResult {
        self.call::<PluginList>(Empty {}).await.unwrap()
    }

    async fn ids(&self) -> Vec<(String, String)> {
        let plugins = self.list().await.plugins;
        plugins.into_iter().map(|it| (it.id, it.version)).collect()
    }

    /// What is in the folder of the extensions, leftovers included.
    fn stored(&self) -> Vec<String> {
        let folder = self.phone.at(".local/share/lace-code/extensions");
        let mut names: Vec<_> = fs::read_dir(folder)
            .unwrap()
            .map(|entry| entry.unwrap().file_name().into_string().unwrap())
            .collect();
        names.sort();
        names
    }
}

fn manifest(name: &str, version: &str) -> String {
    json!({
        "publisher": "Night",
        "name": name,
        "version": version,
        "main": "./main",
        "activationEvents": ["onStartupFinished"],
    })
    .to_string()
}

fn archive(files: &[(&str, &str)]) -> Vec<u8> {
    let mut writer = ZipWriter::new(Cursor::new(Vec::new()));
    for (name, text) in files {
        writer
            .start_file(*name, SimpleFileOptions::default())
            .unwrap();
        writer.write_all(text.as_bytes()).unwrap();
    }
    writer.finish().unwrap().into_inner()
}

fn owl(version: &str) -> Vec<u8> {
    archive(&[
        ("extension.vsixmanifest", "<x/>"),
        ("extension/package.json", &manifest("Owl", version)),
        ("extension/package.nls.json", r#"{"title": "Owl"}"#),
        ("extension/main.js", "exports.activate = () => {}"),
    ])
}

fn write(path: &Path, text: &str) {
    fs::create_dir_all(path.parent().unwrap()).unwrap();
    fs::write(path, text).unwrap();
}

fn pair(id: &str, version: &str) -> (String, String) {
    (id.into(), version.into())
}

#[tokio::test(flavor = "multi_thread")]
async fn an_extension_is_installed_updated_and_removed() {
    let setup = Setup::new().await;
    assert_eq!(setup.ids().await, []);

    let first = setup.install(owl("1.0.0")).await.unwrap();
    assert_eq!(first.id, "night.owl");
    assert!(!first.linked);
    assert_eq!(first.names, Some(json!({"title": "Owl"})));
    assert!(first.folder.as_path().join("main.js").is_file());

    // One with a similar name stays when the other one is updated or removed.
    let files = [
        ("extension/package.json", &*manifest("owl-2", "1.0.0")),
        ("extension/main.js", ""),
    ];
    setup.install(archive(&files)).await.unwrap();
    setup.install(owl("1.1.0")).await.unwrap();
    let both = [pair("night.owl", "1.1.0"), pair("night.owl-2", "1.0.0")];
    assert_eq!(setup.ids().await, both);
    assert_eq!(setup.stored(), ["night.owl-2@1.0.0", "night.owl@1.1.0"]);

    let id = PluginRemoveParams {
        id: "night.owl".into(),
    };
    setup.call::<PluginRemove>(id.clone()).await.unwrap();
    assert_eq!(setup.ids().await, [pair("night.owl-2", "1.0.0")]);
    let again = setup.call::<PluginRemove>(id).await.unwrap_err();
    assert_eq!(again.code, ErrorCode::NotFound);
}

#[tokio::test(flavor = "multi_thread")]
async fn a_wrong_file_changes_nothing() {
    let setup = Setup::new().await;
    setup.install(owl("1.0.0")).await.unwrap();
    let main = ("extension/main.js", "");
    let good = manifest("owl", "2.0.0");
    let good = ("extension/package.json", good.as_str());
    let odd = manifest("../../owl", "2.0.0");
    let mut cut = owl("2.0.0");
    cut.truncate(cut.len() / 2);
    let wrong = [
        b"no archive".to_vec(),
        cut,
        archive(&[main]),
        archive(&[good]),
        archive(&[("extension/package.json", "{"), main]),
        archive(&[("extension/package.json", &odd), main]),
        archive(&[good, main, ("extension/../../../evil.js", "")]),
        archive(&[good, main, ("/evil.js", "")]),
        archive(&[good, main, ("extension/a\\b", "")]),
    ];
    for (index, file) in wrong.into_iter().enumerate() {
        let error = setup.install(file).await.unwrap_err();
        assert_eq!(error.code, ErrorCode::BadExtension, "{index}: {error:?}");
        assert!(!error.message.is_empty());
    }
    assert_eq!(setup.ids().await, [pair("night.owl", "1.0.0")]);
    assert_eq!(setup.stored(), ["night.owl@1.0.0"]);
}

#[tokio::test(flavor = "multi_thread")]
async fn an_own_folder_is_used_in_place() {
    let setup = Setup::new().await;
    setup.install(owl("1.0.0")).await.unwrap();
    let own = setup.phone.at("projects/owl");
    write(&own.join("package.json"), &manifest("owl", "9.0.0"));
    write(&own.join("main.mjs"), "");
    let path = PathParams {
        path: PathBuf::from("~/projects/owl").into(),
    };
    let entry = setup.call::<PluginLink>(path).await.unwrap();
    assert!(entry.linked);
    assert_eq!(entry.folder.as_path(), own.canonicalize().unwrap());
    assert_eq!(setup.stored(), ["night.owl@linked"]);

    // Changes count without another installation.
    write(&own.join("package.json"), &manifest("owl", "9.0.1"));
    assert_eq!(setup.ids().await, [pair("night.owl", "9.0.1")]);
    // A mistake in one extension does not hide the others.
    write(&own.join("package.json"), "{");
    assert_eq!(setup.ids().await, []);

    let id = "night.owl".into();
    setup
        .call::<PluginRemove>(PluginRemoveParams { id })
        .await
        .unwrap();
    assert!(own.join("main.mjs").is_file());
    assert_eq!(setup.stored(), [""; 0]);
}

#[tokio::test(flavor = "multi_thread")]
async fn a_repository_is_cloned() {
    let setup = Setup::new().await;
    let source = setup.phone.at("source");
    write(&source.join("package.json"), &manifest("owl", "3.0.0"));
    write(&source.join("main.cjs"), "");
    let git = |arguments: &[&str]| {
        let done = Command::new("git")
            .args(["-c", "user.name=n", "-c", "user.email=e"])
            .args(arguments)
            .current_dir(&source)
            .output()
            .unwrap();
        assert!(done.status.success(), "{done:?}");
    };
    git(&["init", "-q"]);
    git(&["add", "."]);
    git(&["commit", "-qm", "one"]);
    let clone = |url: &Path| PluginCloneParams {
        url: url.to_str().unwrap().into(),
    };
    let entry = setup.call::<PluginClone>(clone(&source)).await.unwrap();
    assert_eq!((&*entry.id, entry.linked), ("night.owl", false));

    let nowhere = setup
        .call::<PluginClone>(clone(&setup.phone.at("no")))
        .await;
    assert_eq!(nowhere.unwrap_err().code, ErrorCode::GitFailed);
    fs::remove_file(source.join("main.cjs")).unwrap();
    git(&["commit", "-qam", "two"]);
    let useless = setup.call::<PluginClone>(clone(&source)).await;
    assert_eq!(useless.unwrap_err().code, ErrorCode::BadExtension);
    assert_eq!(setup.stored(), ["night.owl@3.0.0"]);
}

#[tokio::test(flavor = "multi_thread")]
async fn an_installed_extension_runs() {
    if Command::new("node").arg("--version").output().is_err() {
        eprintln!("node is not installed, so this was not tested");
        return;
    }
    let setup = Setup::new().await;
    let program = "const vscode = require('vscode');
exports.activate = () => vscode.window.showInformationMessage('hoo')";
    let owl = setup
        .install(archive(&[
            ("extension/package.json", &manifest("owl", "1.0.0")),
            ("extension/main.js", program),
        ]))
        .await
        .unwrap();
    let list = setup.list().await;
    let project = setup.phone.at("p");
    fs::create_dir(&project).unwrap();
    let main = list.program.as_path().to_str().unwrap().to_owned();
    let params = LspRunParams {
        folder: project.clone().into(),
        command: vec!["node".into(), main],
    };
    let mut running = setup
        .connection
        .link
        .open(LspRun::NAME, to_value(params).unwrap())
        .unwrap();
    let start = json!({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {
        "rootUri": format!("file://{}", project.display()),
        "initializationOptions": {
            "extensions": [owl.folder],
            "storage": list.storage,
            "settings": {"own": {}, "project": {}},
        },
    }});
    let started = json!({"jsonrpc": "2.0", "method": "initialized", "params": {}});
    for message in [start, started] {
        let line = format!("{message}\n");
        running.input.send(line.as_bytes()).await.unwrap();
    }
    let mut text = String::new();
    let hoo = |text: &str| {
        text.lines()
            .filter_map(|line| serde_json::from_str::<Value>(line).ok())
            .any(|message| message["params"]["message"] == "hoo")
    };
    while !hoo(&text) {
        let part = timeout(TIMEOUT, running.output.next())
            .await
            .expect("no message");
        text += std::str::from_utf8(&part.expect("the program ended")).unwrap();
    }
    assert!(File::open(list.storage.as_path()).is_ok());
}
