// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.components

import org.junit.Assert.assertEquals
import org.junit.Test

class PickerPanelTest {
    @Test fun defaultsAndSmallWindows() {
        assertEquals(400f, pickerHeight(800f, 0), .01f)
        assertEquals(600f, pickerHeight(800f, 1), .01f)
        assertEquals(736f, pickerHeight(800f, 2), .01f)
        assertEquals(370f, pickerHeight(560f, 0), .01f)
        assertEquals(320f, pickerHeight(320f, 1), .01f)
    }
}
