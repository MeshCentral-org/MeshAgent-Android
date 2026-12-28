package com.meshcentral.agent

import org.junit.Assert.assertEquals
import org.junit.Test

// Keys, touches and moving the cursor between lines.
class DesktopInputTest {
    @Test
    fun decodesLegacyAndExtendedKeyActions() {
        assertEquals(true, decodeKeyDown(0))
        assertEquals(true, decodeKeyDown(4))
        assertEquals(false, decodeKeyDown(1))
        assertEquals(false, decodeKeyDown(3))
        for (action in listOf(-1, 2, 5, 255)) assertEquals(null, decodeKeyDown(action))
    }

    @Test
    fun turnsTouchContactsIntoPointerFlags() {
        assertEquals(0x02, touchToPointerFlags(0x00010000 or 0x2 or 0x4))
        assertEquals(0x00, touchToPointerFlags(0x00020000 or 0x2 or 0x4))
        assertEquals(0x04, touchToPointerFlags(0x00040000))
        assertEquals(null, touchToPointerFlags(0))
    }

    @Test
    fun movesTheCursorBetweenLines() {
        val text = "first\nab\n\nlonger line"
        assertEquals(8, cursorOnNextLine(text, 4, 1)) // This line is shorter, so go to its end.
        assertEquals(1, cursorOnNextLine(text, 7, -1))
        assertEquals(9, cursorOnNextLine(text, 7, 1)) // The empty line.
        assertEquals(10, cursorOnNextLine(text, 9, 1))
        assertEquals(6, cursorOnNextLine(text, 9, -1))
        assertEquals(0, cursorOnNextLine(text, 3, -1))
        assertEquals(text.length, cursorOnNextLine(text, 12, 1))
        assertEquals(0, cursorOnNextLine("", 0, -1))
        assertEquals(0, cursorOnNextLine("", 0, 1))
        assertEquals(0, cursorOnNextLine("\nabc", 2, -1))
    }
}
