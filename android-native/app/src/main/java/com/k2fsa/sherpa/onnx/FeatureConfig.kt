// SPDX-License-Identifier: Apache-2.0
// Adapted from k2-fsa/sherpa-onnx v1.12.20, sherpa-onnx/kotlin-api/FeatureConfig.kt
package com.k2fsa.sherpa.onnx

data class FeatureConfig(
    var sampleRate: Int = 16000,
    var featureDim: Int = 80,
    var dither: Float = 0.0f
)

fun getFeatureConfig(sampleRate: Int, featureDim: Int): FeatureConfig {
    return FeatureConfig(sampleRate = sampleRate, featureDim = featureDim)
}
