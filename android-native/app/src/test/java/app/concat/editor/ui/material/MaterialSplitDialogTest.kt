package app.concat.editor.ui.material

import org.junit.Assert.assertEquals
import org.junit.Test

class MaterialSplitDialogTest {
    @Test fun narrowWindowsKeepSideMargins() {
        assertEquals(280, splitDialogWidthDp(320))
        assertEquals(320, splitDialogWidthDp(360))
    }

    @Test fun largeWindowsKeepTheChoicesCompact() {
        assertEquals(320, splitDialogWidthDp(412))
        assertEquals(320, splitDialogWidthDp(840))
    }
}
