//! Searching a project through a real connection to the real host.

mod phone;

use std::ffi::OsStr;
use std::fs;
use std::os::unix::ffi::OsStrExt;
use std::os::unix::fs::symlink;

use lace_client::Connection;
use lace_proto::{ErrorCode, FindFiles, FindFilesParams, FindFilesResult};
use phone::Phone;
use tokio::process::Child;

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

    fn put(&self, path: &str, content: &str) {
        let path = self.phone.at(path);
        fs::create_dir_all(path.parent().unwrap()).unwrap();
        fs::write(path, content).unwrap();
    }

    async fn files(
        &self,
        folder: &str,
        query: &str,
        refresh: bool,
    ) -> Result<FindFilesResult, ErrorCode> {
        let params = FindFilesParams {
            folder: self.phone.at(folder).into(),
            query: query.into(),
            limit: 50,
            refresh,
        };
        let answer = self.connection.link.call::<FindFiles>(&params).await;
        answer.map_err(|error| error.code)
    }
}

fn paths(found: &FindFilesResult) -> Vec<String> {
    let mut paths: Vec<_> = found
        .files
        .iter()
        .map(|file| file.path.as_path().to_string_lossy().into_owned())
        .collect();
    paths.sort();
    paths
}

#[tokio::test]
async fn files_are_found_without_ignored_ones() {
    let setup = Setup::new().await;
    for path in [
        "p/src/main.rs",
        "p/.github/build.yml",
        "p/target/main.o",
        "p/.git/main",
        "p/node_modules/a/main.js",
        "p/.lace-save-1/main",
        "outside/main.rs",
    ] {
        setup.put(path, "");
    }
    setup.put("p/.gitignore", "/target\n");
    symlink(setup.phone.at("outside"), setup.phone.at("p/linked")).unwrap();
    symlink(
        setup.phone.at("outside/main.rs"),
        setup.phone.at("p/link-main.rs"),
    )
    .unwrap();

    let found = setup.files("p", "main", false).await.unwrap();
    assert_eq!(paths(&found), ["link-main.rs", "src/main.rs"]);
    assert_eq!(found.total, 2);
    let all = setup.files("p", "", false).await.unwrap();
    assert_eq!(
        paths(&all),
        [
            ".github/build.yml",
            ".gitignore",
            "link-main.rs",
            "src/main.rs"
        ]
    );
}

#[tokio::test]
async fn the_list_is_read_again_only_when_asked() {
    let setup = Setup::new().await;
    setup.put("p/one.txt", "");
    setup.put("q/one.txt", "");
    assert_eq!(setup.files("p", "txt", true).await.unwrap().total, 1);
    setup.put("p/two.txt", "");
    assert_eq!(setup.files("p", "txt", false).await.unwrap().total, 1);
    assert_eq!(setup.files("p", "txt", true).await.unwrap().total, 2);
    assert_eq!(setup.files("q", "txt", false).await.unwrap().total, 1);
}

#[tokio::test]
async fn unusual_names_and_missing_folders() {
    let setup = Setup::new().await;
    setup.put("p/a", "");
    let name = OsStr::from_bytes(b"na\xffme");
    fs::write(setup.phone.at("p").join(name), "").unwrap();
    let found = setup.files("p", "name", false).await;
    // The broken letter is replaced for the search, but the path stays usable.
    let found = found.unwrap();
    assert_eq!(found.files[0].path.as_path(), name);
    assert!(found.files[0].matches.is_empty());

    let missing = setup.files("nowhere", "a", false).await;
    assert_eq!(missing.unwrap_err(), ErrorCode::NotFound);
    let file = setup.files("p/a", "a", false).await;
    assert_eq!(file.unwrap_err(), ErrorCode::NotADirectory);
}
