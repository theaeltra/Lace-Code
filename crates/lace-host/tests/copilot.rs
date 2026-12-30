//! Copilot's engine as the app sees it. The real download has a test in lace-agent.

mod phone;

use std::fs;

use lace_proto::{CopilotInstall, CopilotRemove, CopilotState, Empty, ErrorCode};
use phone::Phone;

const IS_SUPPORTED: bool = cfg!(all(target_os = "android", target_arch = "aarch64"));

#[tokio::test]
async fn the_engine_is_there_only_after_the_user_installed_it() {
    let phone = Phone::new();
    let (connection, _host) = phone.start().await;
    let link = &connection.link;

    let state = link.call::<CopilotState>(&Empty {}).await.unwrap();
    assert_eq!(state.supported, IS_SUPPORTED);
    assert!(!state.installed);
    assert!(state.download > 50_000_000);

    // Nothing to remove is fine.
    let state = link.call::<CopilotRemove>(&Empty {}).await.unwrap();
    assert!(!state.installed);

    let engine = phone.at(".local/share/lace-code/copilot/engine-2.0.16");
    fs::create_dir_all(&engine).unwrap();
    fs::write(engine.join("copilot-runtime"), "").unwrap();
    let state = link.call::<CopilotState>(&Empty {}).await.unwrap();
    assert!(state.installed);

    let state = link.call::<CopilotRemove>(&Empty {}).await.unwrap();
    assert!(!state.installed);
    assert!(!engine.exists());
}

#[tokio::test]
async fn another_system_gets_no_engine() {
    if IS_SUPPORTED {
        return;
    }
    let phone = Phone::new();
    let (connection, _host) = phone.start().await;
    let error = connection
        .link
        .call::<CopilotInstall>(&Empty {})
        .await
        .unwrap_err();
    assert_eq!(error.code, ErrorCode::Unsupported);
}
