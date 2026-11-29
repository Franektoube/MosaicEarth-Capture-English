package app.mosaicearth.capture.rtk

import kotlin.math.hypot

data class ParsedGga(
    val utcTimeStr: String,
    val latitude: Double,
    val longitude: Double,
    val fixQuality: RtkFixQuality,
    val satellites: Int,
    val hdop: Double,
    val orthometricAltM: Double,
    val geoidSepM: Double,
    val diffAgeSec: Double?,
)

data class ParsedGst(
    val utcTimeStr: String,
    val rmsM: Double,
    val sigmaLatM: Double,
    val sigmaLonM: Double,
    val sigmaAltM: Double,
)

object NmeaParser {
    fun hasValidChecksum(sentence: String): Boolean {
        val trimmed = sentence.trim()
        if (!trimmed.startsWith('$')) return false
        val star = trimmed.lastIndexOf('*')
        if (star <= 1 || star + 3 != trimmed.length) return false
        val expected = trimmed.substring(star + 1).toIntOrNull(16) ?: return false
        var xor = 0
        for (i in 1 until star) {
            xor = xor xor trimmed[i].code
        }
        return xor == expected
    }

    fun parseGga(sentence: String): ParsedGga? {
        val clean = sentence.trim()
        if (!hasValidChecksum(clean)) return null
        val body = clean.substring(1, clean.lastIndexOf('*'))
        val fields = body.split(',')
        if (fields.size < 15) return null
        val type = fields[0]
        if (type.length < 5 || !type.endsWith("GGA")) return null

        val qualityCode = fields[6].toIntOrNull() ?: return null
        val fixQuality = RtkFixQuality.fromNmeaCode(qualityCode)
        val lat = parseCoord(fields[2], fields[3], isLat = true) ?: return null
        val lon = parseCoord(fields[4], fields[5], isLat = false) ?: return null
        val sats = fields[7].toIntOrNull() ?: 0
        val hdop = fields[8].toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 } ?: 1.0
        val orthoAlt = fields[9].toDoubleOrNull()?.takeIf { it.isFinite() } ?: return null
        val geoidSep = fields[11].toDoubleOrNull()?.takeIf { it.isFinite() } ?: 0.0
        val age = fields[13].toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }

        return ParsedGga(
            utcTimeStr = fields[1],
            latitude = lat,
            longitude = lon,
            fixQuality = fixQuality,
            satellites = sats,
            hdop = hdop,
            orthometricAltM = orthoAlt,
            geoidSepM = geoidSep,
            diffAgeSec = age,
        )
    }

    fun parseGst(sentence: String): ParsedGst? {
        val clean = sentence.trim()
        if (!hasValidChecksum(clean)) return null
        val body = clean.substring(1, clean.lastIndexOf('*'))
        val fields = body.split(',')
        if (fields.size < 9) return null
        val type = fields[0]
        if (type.length < 5 || !type.endsWith("GST")) return null

        val rms = fields[2].toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
        val sLat = fields[6].toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 } ?: return null
        val sLon = fields[7].toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 } ?: return null
        val sAlt = fields[8].toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 } ?: return null

        return ParsedGst(
            utcTimeStr = fields[1],
            rmsM = rms,
            sigmaLatM = sLat,
            sigmaLonM = sLon,
            sigmaAltM = sAlt,
        )
    }

    /**
     * Parses Emlid Reach LLH text streaming lines (e.g. TCP port 9001 default LLH output):
     * `YYYY/MM/DD HH:MM:SS.sss lat lon height Q ns sdn sde sdu sdne sdeu sdun age ratio`
     */
    fun parseLlhLine(line: String, receivedElapsedMs: Long, receivedWallMs: Long): RtkFix? {
        val parts = line.trim().split(Regex("\\s+"))
        if (parts.size < 10) return null
        if (!parts[0].matches(Regex("\\d{4}/\\d{2}/\\d{2}"))) return null
        if (!parts[1].matches(Regex("\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?"))) return null
        val lat = parts[2].toDoubleOrNull()?.takeIf { it.isFinite() && it in -90.0..90.0 } ?: return null
        val lon = parts[3].toDoubleOrNull()?.takeIf { it.isFinite() && it in -180.0..180.0 } ?: return null
        val ellipAlt = parts[4].toDoubleOrNull()?.takeIf { it.isFinite() } ?: return null
        val qCode = parts[5].toIntOrNull() ?: return null
        val sats = parts[6].toIntOrNull() ?: 0
        val sdn = parts[7].toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.05
        val sde = parts[8].toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.05
        val sdu = parts[9].toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.10
        val age = parts.getOrNull(13)?.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }
        val fixQuality = RtkFixQuality.fromLlhQuality(qCode)
        val horz = hypot(sdn, sde).coerceAtLeast(0.005)
        val vert = sdu.coerceAtLeast(0.008)
        return RtkFix(
            latitude = lat,
            longitude = lon,
            orthometricAltM = ellipAlt,
            geoidSepM = 0.0,
            ellipsoidalAltM = ellipAlt,
            fixQuality = fixQuality,
            satellites = sats,
            hdop = 1.0,
            diffAgeSec = age,
            sigmaLatM = sdn,
            sigmaLonM = sde,
            sigmaAltM = sdu,
            horizontalAccuracyM = horz,
            verticalAccuracyM = vert,
            utcTimeStr = parts[1].replace(":", ""),
            receivedElapsedMs = receivedElapsedMs,
            receivedWallMs = receivedWallMs,
        )
    }

    private fun parseCoord(raw: String, hemi: String, isLat: Boolean): Double? {
        if (raw.isBlank()) return null
        val dot = raw.indexOf('.')
        if (dot < 3) return null
        val degDigits = if (isLat) 2 else 3
        if (dot < degDigits + 2) return null
        val deg = raw.substring(0, degDigits).toDoubleOrNull() ?: return null
        val min = raw.substring(degDigits).toDoubleOrNull() ?: return null
        if (min !in 0.0..<60.0) return null
        val value = deg + min / 60.0
        val signed = when (hemi.uppercase()) {
            "N", "E" -> value
            "S", "W" -> -value
            else -> return null
        }
        val maxAbs = if (isLat) 90.0 else 180.0
        return signed.takeIf { it.isFinite() && it in -maxAbs..maxAbs }
    }
}

/**
 * Combines streaming NMEA GGA + GST (or LLH) lines into complete [RtkFix] packets.
 */
class NmeaStreamAssembler {
    private var lastGst: ParsedGst? = null
    private var lastGstElapsedMs: Long = 0L

    fun feed(line: String, receivedElapsedMs: Long, receivedWallMs: Long): Pair<RtkFix?, Boolean> {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return null to false

        if (trimmed.startsWith('$')) {
            NmeaParser.parseGst(trimmed)?.let { gst ->
                lastGst = gst
                lastGstElapsedMs = receivedElapsedMs
                return null to false
            }
            val gga = NmeaParser.parseGga(trimmed) ?: return null to false
            val gst = lastGst?.takeIf { receivedElapsedMs - lastGstElapsedMs in 0L..5000L }
            val (sLat, sLon, sAlt) = if (gst != null) {
                Triple(gst.sigmaLatM, gst.sigmaLonM, gst.sigmaAltM)
            } else {
                fallbackSigmas(gga.fixQuality, gga.hdop)
            }
            val horz = hypot(sLat, sLon).coerceAtLeast(0.005)
            val vert = sAlt.coerceAtLeast(0.008)
            val fix = RtkFix(
                latitude = gga.latitude,
                longitude = gga.longitude,
                orthometricAltM = gga.orthometricAltM,
                geoidSepM = gga.geoidSepM,
                ellipsoidalAltM = gga.orthometricAltM + gga.geoidSepM,
                fixQuality = gga.fixQuality,
                satellites = gga.satellites,
                hdop = gga.hdop,
                diffAgeSec = gga.diffAgeSec,
                sigmaLatM = sLat,
                sigmaLonM = sLon,
                sigmaAltM = sAlt,
                horizontalAccuracyM = horz,
                verticalAccuracyM = vert,
                utcTimeStr = gga.utcTimeStr,
                receivedElapsedMs = receivedElapsedMs,
                receivedWallMs = receivedWallMs,
            )
            return fix to (gst != null)
        }

        val llh = NmeaParser.parseLlhLine(trimmed, receivedElapsedMs, receivedWallMs)
        return llh to (llh != null)
    }

    private fun fallbackSigmas(quality: RtkFixQuality, hdop: Double): Triple<Double, Double, Double> {
        val h = hdop.coerceIn(0.5, 10.0)
        return when (quality) {
            RtkFixQuality.RTK_FIX -> Triple(0.014, 0.014, 0.025)
            RtkFixQuality.RTK_FLOAT -> Triple(0.20 * h, 0.20 * h, 0.35 * h)
            RtkFixQuality.DGPS -> Triple(0.60 * h, 0.60 * h, 1.00 * h)
            RtkFixQuality.SINGLE -> Triple(2.50 * h, 2.50 * h, 4.00 * h)
            else -> Triple(10.0, 10.0, 15.0)
        }
    }
}
