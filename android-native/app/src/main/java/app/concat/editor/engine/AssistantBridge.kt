// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.engine

import kotlinx.coroutines.flow.SharedFlow

/** Trusted UI-only bridge. Every method other than changes may block.
 * No fake assistant, arbitrary model JSON or second project API. */
interface AssistantAccess { val assistant: AssistantBridge }
interface AssistantBridge {
    val changes: SharedFlow<Unit>
    fun connect(path: String, language: String, words: String, lockedTracks: List<String>)
    fun snapshot(): String
    fun models(): String
    fun send(input: String, edit: Boolean, connection: String, version: ULong, references: List<String>): String
    fun decideTool(id: String, approve: Boolean)
    fun setToolMode(mode: Int)
    fun confirmRecovery(id: String, decision: String)
    fun inspectRecovery()
    fun stop()
    fun manuscript(): String
    fun editManuscript(text: String): String
    fun saveManuscript(): String
    fun selectVersion(version: ULong): String
    fun acceptCandidate(id: String): String
    fun reloadManuscript(discard: Boolean): String
    fun history(): String
    fun versionText(version: ULong): String
    fun candidateText(id: String): String
    fun generate(instruction: String, rewrite: Boolean, connection: String, version: ULong): String
}
