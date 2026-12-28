package com.meshcentral.agent

import android.graphics.Bitmap
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

// MARK: - Tile Fingerprints
// A quick fingerprint of each tile, used to spot what changed on screen.
internal const val TILE_HASH_SEED = 0x811C9DC5.toInt()

internal fun tileHash(pixel: Int, state: Int): Int {
    val h = (state xor pixel) * 16777619
    return h xor (h ushr 15)
}

// MARK: - Picture Encoder
// Splits the screen into tiles and sends only the ones that changed.
class DesktopFrameEncoder {
    private var tilesWide: Int = 0
    private var tilesHigh: Int = 0
    private var frameWidth: Int = 0
    private var frameHeight: Int = 0
    private var tilesCount: Int = 0
    private var oldcrcs: IntArray? = null
    private var newcrcs: IntArray? = null
    // Used again for every tile to save memory.
    private val tilePixels = IntArray(64 * 64)
    private val refreshState = FrameRefreshState()
    // Tiles last sent at lower quality. They are sent again once the screen settles.
    private var drafts = BooleanArray(0)
    private var sendingDraft = false
    val hasDrafts: Boolean get() = drafts.any { it }

    fun requestFullFrame() {
        refreshState.request()
    }

    private fun markSent(tile: Int) {
        oldcrcs!![tile] = newcrcs!![tile]
        drafts[tile] = sendingDraft
    }

    // MARK: - Finding and Sending Changes
    // With allowDraft, big changes are sent at lower quality to keep up.
    fun encode(bitmap: Bitmap, allowDraft: Boolean = false, sink: (ByteString) -> Unit): Boolean {
        if (frameWidth != bitmap.width || frameHeight != bitmap.height || oldcrcs == null || newcrcs == null) {
            frameWidth = bitmap.width
            frameHeight = bitmap.height
            tilesWide = (bitmap.width + 63) / 64
            tilesHigh = (bitmap.height + 63) / 64
            tilesCount = tilesWide * tilesHigh
            oldcrcs = IntArray(tilesCount)
            newcrcs = IntArray(tilesCount)
            drafts = BooleanArray(tilesCount)
            refreshState.request()
        }

        val refresh = refreshState.pending()
        computeAllHashes(bitmap)
        var changedTiles = 0
        for (i in 0 until tilesCount) {
            if (refresh != null || oldcrcs!![i] != newcrcs!![i]) changedTiles++
        }
        sendingDraft = allowDraft && refresh == null && changedTiles * 100 >= tilesCount * DRAFT_PERCENT
        if (!sendingDraft && refresh == null) {
            // The screen has settled, so send the lower quality tiles again.
            for (i in 0 until tilesCount) {
                if (drafts[i] && oldcrcs!![i] == newcrcs!![i]) {
                    oldcrcs!![i] = newcrcs!![i].inv()
                    changedTiles++
                }
            }
        }
        if (changedTiles == 0) return false

        if (refresh != null || ((changedTiles * 100) >= (tilesCount * 85))) {
            val command = buildImageCommand(bitmap, 0, 0, bitmap.width, bitmap.height) ?: return false
            sink(command)
            for (i in 0 until tilesCount) markSent(i)
            // If a new request came in while encoding, it still gets its own full picture.
            if (refresh != null) refreshState.delivered(refresh)
            return true
        }

        var sendx = -1
        var sendy = 0
        var sendw = 0
        for (i in 0 until tilesHigh) {
            for (j in 0 until tilesWide) {
                val tileNumber = (i * tilesWide) + j
                if (oldcrcs!![tileNumber] != newcrcs!![tileNumber]) {
                    markSent(tileNumber)
                    if (sendx == -1) {
                        sendx = j
                        sendy = i
                        sendw = 1
                    } else {
                        sendw += 1
                    }
                } else if (sendx != -1) {
                    sendSubBitmapRow(bitmap, sendx, sendy, sendw, sink)
                    sendx = -1
                }
            }
            if (sendx != -1) {
                sendSubBitmapRow(bitmap, sendx, sendy, sendw, sink)
                sendx = -1
            }
        }
        if (sendx != -1) {
            sendSubBitmapRow(bitmap, sendx, sendy, sendw, sink)
        }
        return true
    }

    private fun sendSubBitmapRow(bitmap: Bitmap, x: Int, y: Int, w: Int, sink: (ByteString) -> Unit) {
        var h = y + 1
        var exit = false
        while (h < tilesHigh) {
            for (xx in x until (x + w)) {
                val tileNumber = (h * tilesWide) + xx
                if (oldcrcs!![tileNumber] == newcrcs!![tileNumber]) {
                    exit = true
                    break
                }
            }
            if (!exit) {
                for (xx in x until (x + w)) {
                    val tileNumber = (h * tilesWide) + xx
                    markSent(tileNumber)
                }
            } else {
                break
            }
            h++
        }
        h -= y
        val command = buildImageCommand(bitmap, x * 64, y * 64, w * 64, h * 64)
        if (command == null) {
            // These tiles are already marked as sent, so send the whole screen next time.
            refreshState.request()
            return
        }
        sink(command)
    }

    // MARK: - Checking for Changes
    private fun computeAllHashes(bitmap: Bitmap) {
        for (i in 0 until tilesCount) newcrcs!![i] = TILE_HASH_SEED
        for (y in 0 until tilesHigh) {
            var h = 64
            if (((y * 64) + 64) > bitmap.height) h = bitmap.height - (y * 64)
            for (x in 0 until tilesWide) {
                var w = 64
                if (((x * 64) + 64) > bitmap.width) w = bitmap.width - (x * 64)
                val t = (y * tilesWide) + x
                val count = w * h
                bitmap.getPixels(tilePixels, 0, w, x * 64, y * 64, w, h)
                var hash = newcrcs!![t]
                for (i in 0 until count) hash = tileHash(tilePixels[i], hash)
                newcrcs!![t] = hash
            }
        }
    }

    // MARK: - Building the Image Message
    // Returns null if the image can't be made. An empty image would make the viewer stop updating.
    private fun buildImageCommand(bitmap: Bitmap, x: Int, y: Int, w: Int, h: Int): ByteString? {
        var ww = w
        var hh = h
        if (x + w > bitmap.width) ww = bitmap.width - x
        if (y + h > bitmap.height) hh = bitmap.height - y
        val croppedBitmap = try {
            if (x == 0 && y == 0 && ww == bitmap.width && hh == bitmap.height) {
                bitmap
            } else {
                Bitmap.createBitmap(bitmap, x, y, ww, hh)
            }
        } catch (ex: Exception) {
            return null
        }
        // The screen has no transparency, so leave it out to keep PNG files small.
        croppedBitmap.setHasAlpha(false)

        val bytesOut = ByteArrayOutputStream()
        val dos = DataOutputStream(bytesOut)
        dos.writeShort(27)
        dos.writeShort(8)
        dos.writeInt(0)
        dos.writeShort(3)
        dos.writeShort(0)
        dos.writeShort(x)
        dos.writeShort(y)
        val quality = if (sendingDraft) draftQuality(g_desktop_compressionLevel) else g_desktop_compressionLevel
        val encoded = try {
            when (g_desktop_imageType) {
                2 -> croppedBitmap.compress(Bitmap.CompressFormat.PNG, quality, dos)
                // WebP also uses JPEG here, because WebP takes about ten times longer to make.
                // The viewer accepts either one.
                else -> croppedBitmap.compress(Bitmap.CompressFormat.JPEG, quality, dos)
            }
        } catch (ex: Exception) {
            false
        }
        if (croppedBitmap !== bitmap) croppedBitmap.recycle()
        if (!encoded) return null

        val data = bytesOut.toByteArray()
        val cmdSize = data.size - 8
        data[4] = (cmdSize shr 24).toByte()
        data[5] = (cmdSize shr 16).toByte()
        data[6] = (cmdSize shr 8).toByte()
        data[7] = cmdSize.toByte()
        return data.toByteString()
    }

    private companion object {
        const val DRAFT_PERCENT = 25
    }
}
