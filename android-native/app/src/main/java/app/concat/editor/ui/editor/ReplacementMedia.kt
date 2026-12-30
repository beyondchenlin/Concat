// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import java.io.File
import java.security.MessageDigest

/** Library items may be deleted or downloaded again. The timeline needs stable bytes, including for undo. */
internal object ReplacementMedia {
    fun accepts(kind: String, audio: Boolean): Boolean =
        if (audio) kind == "audio" else kind == "video" || kind == "image"

    // Keep the original display name. Equal content can safely share its immutable file, even across projects.
    fun store(source: File, root: File): File {
        require(source.isFile && source.length() > 0) { "素材文件不可用" }
        val staged = File.createTempFile("replacement-", ".part", root)
        try {
            val hash = MessageDigest.getInstance("SHA-256")
            source.inputStream().use { input ->
                staged.outputStream().use { output ->
                    val buffer = ByteArray(256 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        hash.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                    }
                }
            }
            require(staged.length() > 0 && staged.length() == source.length()) { "素材文件已变化，请重新选择" }
            val key = hash.digest().joinToString("") { "%02x".format(it) }
            val folder = File(root, "replacements/$key")
            check(folder.isDirectory || folder.mkdirs() || folder.isDirectory) { "无法保存替换素材" }
            val target = File(folder, source.name)
            if (!target.isFile || target.length() != staged.length()) {
                check(staged.renameTo(target)) { "无法保存替换素材" }
            }
            return target
        } finally {
            staged.delete()
        }
    }
}
