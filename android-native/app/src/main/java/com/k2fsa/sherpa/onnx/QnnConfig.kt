// SPDX-License-Identifier: Apache-2.0
// Adapted from k2-fsa/sherpa-onnx v1.12.20, sherpa-onnx/kotlin-api/QnnConfig.kt
package com.k2fsa.sherpa.onnx

data class QnnConfig(
    var backendLib: String = "",
    var contextBinary: String = "",
    var systemLib: String = "",
)
