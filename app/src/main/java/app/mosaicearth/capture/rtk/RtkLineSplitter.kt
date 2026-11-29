package app.mosaicearth.capture.rtk

import java.util.Locale

/**
 * Splits chunked UART / BLE / TCP byte streams into trimmed text lines while discarding
 * stray non-ASCII binary framing bytes (RTCM3 / UBX) so adjacent NMEA/LLH sentences stay intact.
 */
class RtkLineSplitter(private val maxLineLen: Int = 512) {
    private val buffer = StringBuilder(128)

    fun feed(bytes: ByteArray, length: Int = bytes.size, onLine: (String) -> Unit) {
        val count = length.coerceIn(0, bytes.size)
        for (i in 0 until count) {
            val b = bytes[i].toInt() and 0xFF
            when {
                b == 0x0A || b == 0x0D -> emitIfNonBlank(onLine)
                b == 0x24 -> { // '$' always begins an NMEA sentence; discard any unframed prefix noise
                    if (buffer.isNotEmpty() && !buffer.startsWith("$")) {
                        buffer.setLength(0)
                    }
                    appendChar('$')
                }
                b == 0x09 || b in 0x20..0x7E -> appendChar(b.toChar())
                else -> buffer.setLength(0) // Binary framing byte
            }
        }
    }

    fun reset() {
        buffer.setLength(0)
    }

    private fun appendChar(ch: Char) {
        if (buffer.length >= maxLineLen) {
            buffer.setLength(0)
            return
        }
        buffer.append(ch)
    }

    private fun emitIfNonBlank(onLine: (String) -> Unit) {
        if (buffer.isEmpty()) return
        val line = buffer.toString().trim()
        buffer.setLength(0)
        if (line.isNotEmpty()) onLine(line)
    }
}

object GnssDeviceHeuristics {
    private val KEYWORDS = listOf(
        "rtk", "gnss", "gps", "hax", "kick", "reach", "emlid", "trimble",
        "leica", "stonex", "chc", "south", "hi-target", "ardusimple", "sparkfun",
        "ublox", "u-blox", "geode", "bad elf", "arrow", "eos", "septentrio",
        "comnav", "tersus", "singular", "quectel", "lc29h", "f9p", "nav",
    )

    fun isLikelyGnssName(name: String): Boolean {
        val low = name.lowercase(Locale.ROOT)
        return KEYWORDS.any { it in low }
    }
}
