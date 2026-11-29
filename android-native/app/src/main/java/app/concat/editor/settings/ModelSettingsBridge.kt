// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.settings

/** Native settings only; not the generic editor or WebView request surface. */
interface ModelSettingsBridge {
    fun providers(): String
    fun snapshot(): String
    fun details(version: ULong, id: String): String
    fun saveConnection(version: ULong, id: String, provider: String, label: String, protocol: String,
                       endpoint: String, model: String, timeoutMs: UInt, outputTokens: UInt, credential: ByteArray): String
    fun setCredential(version: ULong, id: String, bytes: ByteArray): String
    fun deleteCredential(version: ULong, id: String): String
    fun deleteConnection(version: ULong, id: String): String
    fun selectModel(version: ULong, id: String, model: String): String
    fun setContextCapacity(version: ULong, id: String, model: String, capacity: UInt?): String
    fun networkEpoch(): ULong
    fun requestNetwork(version: ULong, id: String, action: String, model: String, epoch: ULong): String
    fun cancel()
}
interface ModelSettingsAccess {
    val modelSettings: ModelSettingsBridge
}
