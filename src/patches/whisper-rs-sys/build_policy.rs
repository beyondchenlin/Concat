// SPDX-License-Identifier: Unlicense
//! Distinguish CMake's tool-selection environment from cache definitions.
pub fn forward_define(key: &str, value: &str) -> bool {
    if value.trim().is_empty() {
        return false;
    }
    if key.starts_with("CMAKE_GENERATOR")
        || key.starts_with("CMAKE_TOOLCHAIN_FILE")
        || key == "CMAKE_BUILD_PARALLEL_LEVEL"
        || key.starts_with("CMAKE_PREFIX_PATH_")
    {
        return false;
    }
    (key.starts_with("WHISPER_") && key != "WHISPER_DONT_GENERATE_BINDINGS")
        || key.starts_with("GGML_")
        || key.starts_with("CMAKE_")
}

/// MSVC's Visual Studio CMake generator may replace its Release defaults
/// with unoptimised cc crate flags. Match the upstream 9373b0e7 fix while
/// preserving our target-specific Android/toolchain policy and explicit flags.
pub fn msvc_release_flags(target_env: &str, explicit: Option<&str>) -> Option<&'static str> {
    if target_env == "msvc" && explicit.is_none_or(|v| v.trim().is_empty()) {
        Some("/MD /O2 /Ob2 /DNDEBUG")
    } else {
        None
    }
}

pub fn android_abi(target: &str) -> Option<&'static str> {
    match target {
        "aarch64-linux-android" => Some("arm64-v8a"),
        "x86_64-linux-android" => Some("x86_64"),
        "i686-linux-android" => Some("x86"),
        "armv7-linux-androideabi" | "thumbv7neon-linux-androideabi" => Some("armeabi-v7a"),
        _ => None,
    }
}

pub fn android_api(value: &str) -> Option<u32> {
    let number = value.strip_prefix("android-").unwrap_or(value);
    number.parse::<u32>().ok().filter(|v| *v >= 21)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn selection_variables_are_not_cache_definitions() {
        for (key, value) in [
            ("CMAKE_GENERATOR", ""),
            ("CMAKE_GENERATOR", "Ninja"),
            ("CMAKE_GENERATOR_aarch64_linux_android", "Ninja"),
            ("CMAKE_GENERATOR_PLATFORM", "x64"),
            ("CMAKE_TOOLCHAIN_FILE", ""),
            (
                "CMAKE_TOOLCHAIN_FILE_aarch64_linux_android",
                "android.toolchain.cmake",
            ),
            ("CMAKE_PREFIX_PATH_aarch64-linux-android", "somewhere"),
            ("CMAKE_BUILD_PARALLEL_LEVEL", "2"),
            ("WHISPER_DONT_GENERATE_BINDINGS", "1"),
            ("GGML_NATIVE", ""),
            ("CMAKE_C_FLAGS", " "),
            ("HOME", "elsewhere"),
        ] {
            assert!(!forward_define(key, value), "{key}");
        }
    }

    #[test]
    fn real_compile_flags_and_explicit_off_survive() {
        for (key, value) in [
            ("GGML_BACKEND_DL", "OFF"),
            ("GGML_CPU_ALL_VARIANTS", "ON"),
            ("CMAKE_BUILD_TYPE", "Release"),
            ("CMAKE_ANDROID_NDK", "D:/verified-ndk"),
            ("CMAKE_SYSTEM_VERSION", "26"),
            ("CMAKE_PREFIX_PATH", "D:/deps"),
            ("WHISPER_COREML", "OFF"),
        ] {
            assert!(forward_define(key, value), "{key}");
        }
    }

    #[test]
    fn release_optimizer_is_msvc_only_and_honors_overrides() {
        let expected = Some("/MD /O2 /Ob2 /DNDEBUG");
        assert_eq!(msvc_release_flags("msvc", None), expected);
        assert_eq!(msvc_release_flags("msvc", Some("")), expected);
        assert_eq!(msvc_release_flags("msvc", Some(" ")), expected);
        assert_eq!(msvc_release_flags("msvc", Some("/MD /O1")), None);
        assert_eq!(msvc_release_flags("gnu", None), None);
        assert_eq!(msvc_release_flags("", None), None);
        assert!(forward_define("CMAKE_C_FLAGS_RELEASE", "/MD /O1"));
        assert!(forward_define("CMAKE_CXX_FLAGS_RELEASE", "/MD /O1"));
    }

    #[test]
    fn android_target_and_platform_are_explicit() {
        assert_eq!(android_abi("aarch64-linux-android"), Some("arm64-v8a"));
        assert_eq!(android_abi("x86_64-linux-android"), Some("x86_64"));
        assert_eq!(android_abi("x86_64-pc-windows-msvc"), None);
        assert_eq!(android_api("26"), Some(26));
        assert_eq!(android_api("android-26"), Some(26));
        assert_eq!(android_api("20"), None);
        assert_eq!(android_api(""), None);
        assert_eq!(android_api("host"), None);
    }
}
