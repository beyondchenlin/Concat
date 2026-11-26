// SPDX-License-Identifier: AGPL-3.0-or-later
//! Exercise the actual public Rust wrapper against the native CPU registry.
//! This test must link and run with the shared-module release configuration
//! as well as with the static backend. It needs no model or network request.

#[test]
fn public_system_info_matches_registered_cpu_backend() {
    let cpu = concat_speech::transcribe::cpu_backend().expect("actual CPU backend");
    assert!(!cpu.is_empty());
    // The app never unloads its registered CPU backend. Query it only
    // after its existing loader has completed.
    let info = whisper_rs::SystemInfo::default();
    let reported = whisper_rs::print_system_info();
    let (_, cpu_info) = reported.split_once("CPU : ").expect("CPU feature report");
    let fields = cpu_info
        .split(" | ")
        .take_while(|s| !s.contains(" : "))
        .collect::<Vec<_>>();
    for (name, value) in [
        ("AVX", info.avx),
        ("AVX2", info.avx2),
        ("FMA", info.fma),
        ("F16C", info.f16c),
    ] {
        assert_eq!(
            value,
            fields.iter().any(|s| *s == format!("{name} = 1")),
            "{name} differs from registered backend: {reported}"
        );
    }
    println!("registered backend: {cpu}; {reported}");
}
