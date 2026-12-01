// SPDX-License-Identifier: Apache-2.0
// Adapted from k2-fsa/sherpa-onnx v1.12.20, sherpa-onnx/kotlin-api/OfflineStream.kt
package com.k2fsa.sherpa.onnx

class OfflineStream(var ptr: Long) {
    init { check(ptr != 0L) { "Local speech stream initialization failed" } }
    fun acceptWaveform(samples: FloatArray, sampleRate: Int) =
        acceptWaveform(ptr, samples, sampleRate)

    protected fun finalize() {
        if (ptr != 0L) {
            delete(ptr)
            ptr = 0
        }
    }

    fun release() = finalize()

    fun use(block: (OfflineStream) -> Unit) {
        try {
            block(this)
        } finally {
            release()
        }
    }

    private external fun acceptWaveform(ptr: Long, samples: FloatArray, sampleRate: Int)
    private external fun delete(ptr: Long)

    companion object {
        init {
            System.loadLibrary("sherpa-onnx-jni")
        }
    }
}
