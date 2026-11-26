#![allow(non_upper_case_globals)]
#![allow(non_camel_case_types)]
#![allow(non_snake_case)]

#[cfg(not(bkcut_whisper_backend_dl))]
include!(concat!(env!("OUT_DIR"), "/bindings.rs"));

#[cfg(bkcut_whisper_backend_dl)]
#[allow(dead_code)]
mod raw {
    include!(concat!(env!("OUT_DIR"), "/bindings.rs"));
}

#[cfg(bkcut_whisper_backend_dl)]
pub use raw::*;
#[cfg(bkcut_whisper_backend_dl)]
mod backend_features;
#[cfg(bkcut_whisper_backend_dl)]
pub use backend_features::{
    ggml_cpu_has_avx, ggml_cpu_has_avx2, ggml_cpu_has_f16c, ggml_cpu_has_fma,
};
