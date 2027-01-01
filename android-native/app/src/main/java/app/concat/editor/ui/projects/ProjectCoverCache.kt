// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.projects

import java.io.File

/** Only holds downsampled covers. Peek is safe on the UI thread and never reads disk. */
internal class ProjectCoverCache<T : Any>(private val capacity: Int = 16) {
    private data class Entry<T>(val modified: Long, val bytes: Long, val image: T)
    private val entries = LinkedHashMap<String, Entry<T>>(16, 0.75f, true)

    @Synchronized fun peek(path: String): T? = entries[path]?.image
    @Synchronized fun forget(path: String) { entries.remove(path) }

    // Called on the IO dispatcher. Do not hold the cache lock during file IO or decoding.
    fun load(path: String, file: File, decode: () -> T?): T? {
        if (!file.isFile) {
            forget(path)
            return null
        }
        val modified = file.lastModified()
        val bytes = file.length()
        val cached = synchronized(this) { entries[path] }
        if (cached != null && cached.modified == modified && cached.bytes == bytes) return cached.image
        val image = decode()
        // A writer may be replacing the PNG. Keep the previous frame and retry next refresh.
        if (file.lastModified() != modified || file.length() != bytes) return peek(path)
        if (image == null) {
            forget(path)
            return null
        }
        synchronized(this) {
            entries[path] = Entry(modified, bytes, image)
            if (entries.size > capacity) entries.remove(entries.keys.first())
        }
        return image
    }
}
