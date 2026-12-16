use super::*;

// issue: KU-035
#[test]
fn many_threads_get_different_temporary_folders_and_names() {
    let threads = |work: fn() -> Vec<String>| -> Vec<String> {
        (0..8).map(|_| std::thread::spawn(work)).collect::<Vec<_>>().into_iter().flat_map(|t| t.join().unwrap()).collect()
    };
    let names = threads(|| (0..40).map(|_| unique()).collect());
    let distinct: std::collections::BTreeSet<&String> = names.iter().collect();
    assert_eq!(distinct.len(), names.len());
    let dirs = threads(|| (0..10).map(|_| temp_dir("ks-unique-test-").unwrap().to_string_lossy().into_owned()).collect());
    let distinct: std::collections::BTreeSet<&String> = dirs.iter().collect();
    assert_eq!(distinct.len(), dirs.len());
    for d in &dirs {
        std::fs::remove_dir(d).unwrap();
    }
}

// issue: KU-036
#[cfg(unix)] // runs /bin/sh
#[test]
fn a_warning_on_stderr_is_not_a_failure_and_the_next_command_is_tried_only_after_a_failure() {
    let sh = |script: &str| strings(&["/bin/sh", "-c", script]);
    assert!(first_that_works(&[sh("echo 'WARNING: deprecated' >&2; echo ok"), sh("exit 1")]).unwrap().contains("ok"));
    assert!(first_that_works(&[sh("exit 3"), sh("echo second")]).unwrap().contains("second"));
    assert!(first_that_works(&[sh("exit 3"), sh("exit 4")]).is_err());
}
