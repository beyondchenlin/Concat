// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.models

import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

internal fun hasVulkanGpu(report: String): Boolean {
    val devices = JSONObject(report).getJSONArray("devices")
    return (0 until devices.length()).any { i ->
        val item = devices.getJSONObject(i)
        val description = item.optString("description").lowercase()
        item.optString("backend") == "vulkan" &&
            item.optString("type") in setOf("gpu", "igpu") &&
            listOf("swiftshader", "llvmpipe", "lavapipe").none { it in description }
    }
}

// Feature flags alone can report Vulkan on a device with no usable driver.
// Keep driver initialization in the disposable worker, outside the editor.
internal suspend fun probeVulkan(binary: File, cache: File): Boolean {
    if (!binary.canExecute()) return false
    val report = File.createTempFile("qwen-devices-", ".json", cache)
    try {
        val child = ProcessBuilder(binary.absolutePath, "--list-devices", "--json")
            .redirectOutput(report).redirectError(File("/dev/null")).start()
        try {
            repeat(50) {
                currentCoroutineContext().ensureActive()
                if (child.waitFor(200, TimeUnit.MILLISECONDS)) {
                    return child.exitValue() == 0 && report.length() in 1L..65536L &&
                        hasVulkanGpu(report.readText())
                }
            }
            return false
        } finally {
            if (child.isAlive) { child.destroyForcibly(); child.waitFor() }
        }
    } finally {
        report.delete()
    }
}

internal class QwenGpuFailure(cause: Exception) : Exception(cause)

internal suspend fun <T> renderWithFallback(
    useGpu: Boolean, onFallback: () -> Unit, render: suspend (Boolean) -> T,
): T {
    if (useGpu) {
        try {
            return render(true)
        } catch (failure: QwenGpuFailure) {
            currentCoroutineContext().ensureActive()
            onFallback()
        }
    }
    return render(false)
}
