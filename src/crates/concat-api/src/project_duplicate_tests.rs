// SPDX-License-Identifier: AGPL-3.0-or-later
//! The native complete-copy transaction through the public request dispatcher.

use super::*;

fn fixture() -> (Api, tempfile::TempDir, String) {
    let temp = tempfile::tempdir().unwrap();
    let location = std::fs::canonicalize(temp.path()).unwrap();
    let mut api = Api::with_dirs(AppDirs::under(&temp.path().join("app")), Arc::new(|_| {}));
    let response = api.dispatch(Request::ProjectCreate {
        location: location.to_string_lossy().into_owned(),
        name: "Original".into(),
        video: None,
    });
    assert!(matches!(response, Response::Result(_)));
    let source = location.join("Original").to_string_lossy().into_owned();
    (api, temp, source)
}

#[test]
fn duplicate_request_returns_a_complete_project_without_opening_a_session() {
    let (mut api, temp, source) = fixture();
    assert!(matches!(
        api.dispatch(Request::ProjectClose {
            path: source.clone(),
            save: false
        }),
        Response::Result(_)
    ));
    let manifest = projects::manifest_path(Path::new(&source));
    let before = std::fs::read(&manifest).unwrap();
    let source_id = concat_host::project_identity::read_persisted(Path::new(&source))
        .unwrap()
        .unwrap();
    let request: Request = serde_json::from_value(serde_json::json!({
        "method": "project.duplicate", "path": source, "name": "Copy"
    }))
    .unwrap();
    let reply = match api.dispatch(request) {
        Response::Result(Reply::Project(info)) => info,
        Response::Error(error) => panic!("copy refused: {error}"),
        _ => panic!("copy did not return project information"),
    };
    assert_eq!(
        std::fs::canonicalize(&reply.path).unwrap(),
        std::fs::canonicalize(temp.path().join("Copy")).unwrap()
    );
    assert_ne!(
        concat_host::project_identity::read_persisted(Path::new(&reply.path))
            .unwrap()
            .unwrap(),
        source_id
    );
    assert_eq!(std::fs::read(manifest).unwrap(), before);
    assert_eq!(api.recents()[0].path, reply.path);
    assert!(api.open_projects().holder(&source).is_none());
    assert!(api.open_projects().holder(&reply.path).is_none());
    assert!(api.open_session(&source).is_err());
    assert!(api.open_session(&reply.path).is_err());
}

#[test]
fn duplicate_refuses_an_open_source_and_a_destination_outside_write_roots() {
    let (mut api, temp, source) = fixture();
    let copy = || Request::ProjectDuplicate {
        path: source.clone(),
        name: "Copy".into(),
    };
    assert!(matches!(api.dispatch(copy()), Response::Error(_)));
    assert!(!temp.path().join("Copy").exists());
    assert!(matches!(
        api.dispatch(Request::ProjectClose {
            path: source.clone(),
            save: false
        }),
        Response::Result(_)
    ));
    let allowed = temp.path().join("allowed");
    std::fs::create_dir(&allowed).unwrap();
    api.restrict_writes_to(vec![allowed]);
    assert!(matches!(api.dispatch(copy()), Response::Error(_)));
    assert!(!temp.path().join("Copy").exists());
}

#[cfg(feature = "schema")]
#[test]
fn duplicate_method_has_its_own_project_info_reply_schema() {
    let contract = contract_schema();
    assert_eq!(
        contract["replies"]["project.duplicate"]["$ref"],
        "#/$defs/ProjectInfo"
    );
}
