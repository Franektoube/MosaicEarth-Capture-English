package app.mosaicearth.capture.rtk

import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToLong

object RtkMetadataWriter {
    private val XMP_HEADER = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.US_ASCII)
    private val EXIF_HEADER = "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII)

    fun writeRtkExifAndXmp(jpegFile: File, pose: RtkCameraPose) {
        val exif = ExifInterface(jpegFile)
        val (latStr, latRef) = formatDms(pose.cameraLatitude, posRef = "N", negRef = "S")
        val (lonStr, lonRef) = formatDms(pose.cameraLongitude, posRef = "E", negRef = "W")
        exif.setAttribute(ExifInterface.TAG_GPS_LATITUDE, latStr)
        exif.setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, latRef)
        exif.setAttribute(ExifInterface.TAG_GPS_LONGITUDE, lonStr)
        exif.setAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF, lonRef)

        val altMm = (abs(pose.cameraAltitudeM) * 1000.0).roundToLong().coerceAtLeast(0L)
        exif.setAttribute(ExifInterface.TAG_GPS_ALTITUDE, "$altMm/1000")
        exif.setAttribute(ExifInterface.TAG_GPS_ALTITUDE_REF, if (pose.cameraAltitudeM < 0.0) "1" else "0")

        val hErrMm = (pose.horzAccuracyM * 1000.0).roundToLong().coerceIn(1L, 1_000_000L)
        exif.setAttribute(ExifInterface.TAG_GPS_H_POSITIONING_ERROR, "$hErrMm/1000")

        val dopApprox = (pose.horzAccuracyM / 0.015).coerceIn(0.1, 99.9)
        exif.setAttribute(ExifInterface.TAG_GPS_DOP, "${(dopApprox * 100.0).roundToLong()}/100")

        val utcDate = Date(pose.capturedWallMs)
        val dateFmt = SimpleDateFormat("yyyy:MM:dd", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        exif.setAttribute(ExifInterface.TAG_GPS_DATESTAMP, dateFmt.format(utcDate))
        exif.setAttribute(ExifInterface.TAG_GPS_TIMESTAMP, timeFmt.format(utcDate))
        exif.saveAttributes()

        val rawBytes = jpegFile.readBytes()
        val withXmp = injectXmpIntoJpeg(rawBytes, buildXmpXml(pose))
        val tmp = File(jpegFile.parentFile, "${jpegFile.name}.xmp.tmp")
        try {
            tmp.writeBytes(withXmp)
            check(tmp.renameTo(jpegFile) || run {
                tmp.copyTo(jpegFile, overwrite = true)
                true
            }) { "No s'ha pogut actualitzar el paquet XMP de la fotografia." }
        } finally {
            tmp.delete()
        }
    }

    internal fun formatDms(decimalDeg: Double, posRef: String, negRef: String): Pair<String, String> {
        val ref = if (decimalDeg < 0.0) negRef else posRef
        val v = abs(decimalDeg)
        var d = floor(v).toLong()
        val remMin = (v - d) * 60.0
        var m = floor(remMin).toLong()
        var secHundredThousandths = ((remMin - m) * 60.0 * 100_000.0).roundToLong()
        if (secHundredThousandths >= 6_000_000L) {
            secHundredThousandths -= 6_000_000L
            m += 1L
        }
        if (m >= 60L) {
            m -= 60L
            d += 1L
        }
        return "$d/1,$m/1,$secHundredThousandths/100000" to ref
    }

    fun buildXmpXml(pose: RtkCameraPose): String {
        val rtkFlag = when (pose.fixQuality) {
            RtkFixQuality.RTK_FIX -> 50
            RtkFixQuality.RTK_FLOAT -> 34
            RtkFixQuality.DGPS, RtkFixQuality.PPS -> 18
            else -> 16
        }
        val sigmaXY = (pose.horzAccuracyM / 1.41421356).coerceAtLeast(0.004)
        val latStr = String.format(Locale.US, "%.9f", pose.cameraLatitude)
        val lonStr = String.format(Locale.US, "%.9f", pose.cameraLongitude)
        val altStr = String.format(Locale.US, "%.4f", pose.cameraAltitudeM)
        val hAccStr = String.format(Locale.US, "%.4f", pose.horzAccuracyM)
        val vAccStr = String.format(Locale.US, "%.4f", pose.vertAccuracyM)
        val sXyStr = String.format(Locale.US, "%.4f", sigmaXY)
        val yawStr = String.format(Locale.US, "%.2f", pose.yawDeg)
        val pitchStr = String.format(Locale.US, "%.2f", pose.pitchDeg)
        val rollStr = String.format(Locale.US, "%.2f", pose.rollDeg)

        return buildString {
            append("""<?xpacket begin="" id="W5M0MpCehiHzreSzNTczkc9d"?>""")
            append("""<x:xmpmeta xmlns:x="adobe:ns:meta/">""")
            append("""<rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">""")
            append("""<rdf:Description rdf:about="" """)
            append("""xmlns:Camera="http://pix4d.com/camera/1.0/" """)
            append("""xmlns:drone-dji="http://www.dji.com/drone-dji/1.0/" """)
            append("""xmlns:mosaicearth="https://mosaicearth.app/ns/rtk/1.0/" """)
            append("""Camera:GPSXYAccuracy="$hAccStr" """)
            append("""Camera:GPSZAccuracy="$vAccStr" """)
            append("""drone-dji:GpsLatitude="$latStr" """)
            append("""drone-dji:GpsLongitude="$lonStr" """)
            append("""drone-dji:AbsoluteAltitude="$altStr" """)
            append("""drone-dji:RtkFlag="$rtkFlag" """)
            append("""drone-dji:RtkStdLat="$sXyStr" """)
            append("""drone-dji:RtkStdLon="$sXyStr" """)
            append("""drone-dji:RtkStdHgt="$vAccStr" """)
            append("""drone-dji:GimbalYawDegree="$yawStr" """)
            append("""drone-dji:GimbalPitchDegree="$pitchStr" """)
            append("""drone-dji:GimbalRollDegree="$rollStr" """)
            append("""mosaicearth:FixQuality="${pose.fixQuality.name}" """)
            append("""mosaicearth:VerticalCrs="${pose.altitudeMode.crsTag}" """)
            append("""mosaicearth:LeverArmApplied="${pose.leverArmApplied}"/>""")
            append("""</rdf:RDF></x:xmpmeta><?xpacket end="w"?>""")
        }
    }

    fun injectXmpIntoJpeg(jpegBytes: ByteArray, xmpXml: String): ByteArray {
        require(jpegBytes.size >= 4 && jpegBytes[0] == 0xFF.toByte() && jpegBytes[1] == 0xD8.toByte()) {
            "Not a valid JPEG buffer"
        }
        val xmpBody = xmpXml.toByteArray(Charsets.UTF_8)
        val payloadLen = XMP_HEADER.size + xmpBody.size + 2
        require(payloadLen <= 65535) { "XMP payload exceeds APP1 segment limit" }

        val prefix = ByteArrayOutputStream(jpegBytes.size + payloadLen + 16)
        val suffix = ByteArrayOutputStream(jpegBytes.size)
        prefix.write(jpegBytes, 0, 2) // SOI FF D8

        var pos = 2
        var passedMetadataHeader = false
        while (pos < jpegBytes.size) {
            if (jpegBytes[pos] != 0xFF.toByte()) {
                val target = if (passedMetadataHeader) suffix else prefix
                target.write(jpegBytes, pos, jpegBytes.size - pos)
                break
            }
            var markerPos = pos
            while (markerPos < jpegBytes.size && jpegBytes[markerPos] == 0xFF.toByte()) {
                markerPos++
            }
            if (markerPos >= jpegBytes.size) {
                val target = if (passedMetadataHeader) suffix else prefix
                target.write(jpegBytes, pos, jpegBytes.size - pos)
                break
            }
            val marker = jpegBytes[markerPos].toInt() and 0xFF
            if (marker == 0xDA || marker == 0xD9) {
                suffix.write(jpegBytes, pos, jpegBytes.size - pos)
                break
            }
            if (marker == 0x01 || marker in 0xD0..0xD7 || marker == 0x00) {
                val segEnd = markerPos + 1
                val target = if (passedMetadataHeader) suffix else prefix
                target.write(jpegBytes, pos, segEnd - pos)
                pos = segEnd
                continue
            }
            if (markerPos + 2 >= jpegBytes.size) {
                suffix.write(jpegBytes, pos, jpegBytes.size - pos)
                break
            }
            val segLen = ((jpegBytes[markerPos + 1].toInt() and 0xFF) shl 8) or
                (jpegBytes[markerPos + 2].toInt() and 0xFF)
            val segEnd = (markerPos + 1 + segLen).coerceAtMost(jpegBytes.size)
            val dataStart = markerPos + 3

            val isExistingXmp = marker == 0xE1 &&
                dataStart + XMP_HEADER.size <= segEnd &&
                startsWith(jpegBytes, dataStart, XMP_HEADER)
            if (isExistingXmp) {
                pos = segEnd
                continue
            }

            val isExifOrApp0 = (marker == 0xE0) ||
                (marker == 0xE1 && dataStart + EXIF_HEADER.size <= segEnd && startsWith(jpegBytes, dataStart, EXIF_HEADER))

            if (!passedMetadataHeader && isExifOrApp0) {
                prefix.write(jpegBytes, pos, segEnd - pos)
            } else {
                passedMetadataHeader = true
                suffix.write(jpegBytes, pos, segEnd - pos)
            }
            pos = segEnd
        }

        val out = ByteArrayOutputStream(prefix.size() + payloadLen + 2 + suffix.size())
        out.write(prefix.toByteArray())
        out.write(0xFF)
        out.write(0xE1)
        out.write((payloadLen shr 8) and 0xFF)
        out.write(payloadLen and 0xFF)
        out.write(XMP_HEADER)
        out.write(xmpBody)
        out.write(suffix.toByteArray())
        return out.toByteArray()
    }

    private fun startsWith(haystack: ByteArray, offset: Int, prefix: ByteArray): Boolean {
        if (offset + prefix.size > haystack.size) return false
        for (i in prefix.indices) {
            if (haystack[offset + i] != prefix[i]) return false
        }
        return true
    }
}
