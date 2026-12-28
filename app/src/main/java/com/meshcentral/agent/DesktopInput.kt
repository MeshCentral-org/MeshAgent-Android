package com.meshcentral.agent

// MARK: - Keys
// 0 and 4 mean pressed, 1 and 3 mean released.
internal fun decodeKeyDown(action: Int): Boolean? = when (action) {
    0, 4 -> true
    1, 3 -> false
    else -> null
}

// MARK: - Touch
// Turn a touch from the browser into the same flags as a mouse button.
internal fun touchToPointerFlags(flags: Int): Int? = when {
    (flags and 0x00010000) != 0 -> 0x02
    (flags and 0x00040000) != 0 -> 0x04
    (flags and 0x00020000) != 0 -> 0x00
    else -> null
}
