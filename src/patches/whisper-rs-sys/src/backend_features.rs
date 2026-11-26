// SPDX-License-Identifier: Unlicense
//! The CPU backend owns the compiled-feature flags in a module build.
//! Query the registry's documented feature interface, not a fixed ISA DLL.
use super::raw;
use std::ffi::{c_int, CStr};

/// Queries a flag of the currently registered CPU backend. Like the native
/// CPU feature functions this describes compiled kernels, not just hardware.
/// A missing backend or missing flag does not advertise support.
///
/// # Safety
/// The caller must not concurrently unload the registered CPU backend.
/// The feature table and C strings belong to the backend.
unsafe fn has(feature: &CStr) -> c_int {
    // SAFETY: valid static C strings and the registry API's documented
    // lifetime. A null registry or callback means no available feature.
    unsafe {
        let reg = raw::ggml_backend_reg_by_name(c"CPU".as_ptr());
        if reg.is_null() {
            return 0;
        }
        let address =
            raw::ggml_backend_reg_get_proc_address(reg, c"ggml_backend_get_features".as_ptr());
        if address.is_null() {
            return 0;
        }
        let query: unsafe extern "C" fn(raw::ggml_backend_reg_t) -> *mut raw::ggml_backend_feature =
            std::mem::transmute(address);
        let mut row = query(reg);
        if row.is_null() {
            return 0;
        }
        // The callback's ABI specifies a null-terminated feature array.
        while !(*row).name.is_null() {
            if CStr::from_ptr((*row).name) == feature {
                return (!(*row).value.is_null() && CStr::from_ptr((*row).value) == c"1") as c_int;
            }
            row = row.add(1);
        }
        0
    }
}

macro_rules! feature_query {
    ($name:ident,$flag:expr) => {
        /// Reports the compiled feature of the registered CPU backend.
        ///
        /// # Safety
        /// The registered CPU backend must not be concurrently unloaded.
        pub unsafe extern "C" fn $name() -> c_int {
            // SAFETY: same registry lifetime contract as this function.
            unsafe { has($flag) }
        }
    };
}
feature_query!(ggml_cpu_has_avx, c"AVX");
feature_query!(ggml_cpu_has_avx2, c"AVX2");
feature_query!(ggml_cpu_has_fma, c"FMA");
feature_query!(ggml_cpu_has_f16c, c"F16C");
