// SPDX-License-Identifier: Apache-2.0
// Adapted from k2-fsa/sherpa-onnx v1.12.20, sherpa-onnx/kotlin-api/HomophoneReplacerConfig.kt
package com.k2fsa.sherpa.onnx

data class HomophoneReplacerConfig(
    var dictDir: String = "", // unused
    var lexicon: String = "",
    var ruleFsts: String = "",
)
