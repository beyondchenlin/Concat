// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.profile

/** Private application bridge. It has no network, project, credential-value, or engine methods. */
internal object ProfileNativeBridge {
    @JvmStatic external fun transact(request: String): String
}
