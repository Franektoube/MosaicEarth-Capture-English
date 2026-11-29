package app.mosaicearth.capture

import app.mosaicearth.capture.cloud_processing.buildCloudRtkPayload
import app.mosaicearth.capture.projects.CaptureMedia
import app.mosaicearth.capture.projects.MediaKind
import app.mosaicearth.capture.rtk.GeoTxtEntry
import app.mosaicearth.capture.rtk.GnssDeviceHeuristics
import app.mosaicearth.capture.rtk.LeverArmMath
import app.mosaicearth.capture.rtk.LeverArmProfile
import app.mosaicearth.capture.rtk.MockLocationMapper
import app.mosaicearth.capture.rtk.NmeaParser
import app.mosaicearth.capture.rtk.NmeaStreamAssembler
import app.mosaicearth.capture.rtk.NtripProtocol
import app.mosaicearth.capture.rtk.NtripResponseKind
import app.mosaicearth.capture.rtk.OdmDatasetExporter
import app.mosaicearth.capture.rtk.RawCsvEntry
import app.mosaicearth.capture.rtk.RtkAltitudeMode
import app.mosaicearth.capture.rtk.RtkCameraPose
import app.mosaicearth.capture.rtk.RtkFix
import app.mosaicearth.capture.rtk.RtkFixQuality
import app.mosaicearth.capture.rtk.RtkLineSplitter
import app.mosaicearth.capture.rtk.RtkMetadataWriter
import app.mosaicearth.capture.rtk.UsbChipDriver
import app.mosaicearth.capture.rtk.UsbSerialProtocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import kotlin.math.sqrt

class RtkUnitTest {
    private fun nmea(body: String): String {
        var xor = 0
        for (ch in body) xor = xor xor ch.code
        return "$$body*${xor.toString(16).uppercase().padStart(2, '0')}"
    }

    @Test
    fun parsesGgaAndGstWithChecksumAndSouthernWesternHemisphere() {
        val gga = nmea("GNGGA,101532.20,4221.654321,N,00146.543210,E,4,19,0.7,1045.250,M,49.800,M,1.2,0000")
        val gst = nmea("GNGST,101532.20,0.018,0.015,0.011,12.0,0.010,0.012,0.021")

        assertTrue(NmeaParser.hasValidChecksum(gga))
        assertFalse(NmeaParser.hasValidChecksum(gga.dropLast(2) + "00"))
        assertNull(NmeaParser.parseGga(gga.dropLast(2) + "00"))

        val assembler = NmeaStreamAssembler()
        val (gstRes, _) = assembler.feed(gst, 1000L, 1_700_000_000_000L)
        assertNull(gstRes)

        val (fix, hasGst) = assembler.feed(gga, 1020L, 1_700_000_000_020L)
        assertNotNull(fix)
        assertTrue(hasGst)
        val f = fix!!
        assertEquals(RtkFixQuality.RTK_FIX, f.fixQuality)
        assertEquals(19, f.satellites)
        assertEquals(42.0 + 21.654321 / 60.0, f.latitude, 1e-8)
        assertEquals(1.0 + 46.543210 / 60.0, f.longitude, 1e-8)
        assertEquals(1045.250, f.orthometricAltM, 1e-4)
        assertEquals(49.800, f.geoidSepM, 1e-4)
        assertEquals(1095.050, f.ellipsoidalAltM, 1e-4)
        assertEquals(0.010, f.sigmaLatM, 1e-5)
        assertEquals(0.012, f.sigmaLonM, 1e-5)
        assertEquals(0.021, f.verticalAccuracyM, 1e-5)
        assertEquals(sqrt(0.010 * 0.010 + 0.012 * 0.012), f.horizontalAccuracyM, 1e-5)

        // Southern & Western hemisphere sign test
        val ggaSw = nmea("GPGGA,101533.00,3352.000000,S,07040.000000,W,5,12,1.1,520.0,M,25.0,M,0.8,0000")
        val parsedSw = NmeaParser.parseGga(ggaSw)!!
        assertEquals(RtkFixQuality.RTK_FLOAT, parsedSw.fixQuality)
        assertEquals(-(33.0 + 52.0 / 60.0), parsedSw.latitude, 1e-8)
        assertEquals(-(70.0 + 40.0 / 60.0), parsedSw.longitude, 1e-8)
    }

    @Test
    fun parsesEmlidLlhLinesAccurately() {
        val lineFix = "2026/11/29 11:30:12.400 42.360905350 1.775720167 1095.1234 1 18 0.009 0.011 0.019 0.001 0.002 -0.001 1.00 42.5"
        val fix = NmeaParser.parseLlhLine(lineFix, 5000L, 1_700_000_005_000L)!!
        assertEquals(RtkFixQuality.RTK_FIX, fix.fixQuality)
        assertEquals(18, fix.satellites)
        assertEquals(42.360905350, fix.latitude, 1e-9)
        assertEquals(1.775720167, fix.longitude, 1e-9)
        assertEquals(1095.1234, fix.ellipsoidalAltM, 1e-4)
        assertEquals(sqrt(0.009 * 0.009 + 0.011 * 0.011), fix.horizontalAccuracyM, 1e-5)
        assertEquals(0.019, fix.verticalAccuracyM, 1e-5)

        val lineFloat = "2026/11/29 11:30:13.000 42.3609 1.7757 1095.0 2 14 0.15 0.18 0.25 0 0 0 2.0 2.1"
        assertEquals(RtkFixQuality.RTK_FLOAT, NmeaParser.parseLlhLine(lineFloat, 6000L, 1_700_000_006_000L)!!.fixQuality)

        val lineSingle = "2026/11/29 11:30:14.000 42.3609 1.7757 1095.0 5 8 1.5 1.8 3.2 0 0 0 0.0 0.0"
        assertEquals(RtkFixQuality.SINGLE, NmeaParser.parseLlhLine(lineSingle, 7000L, 1_700_000_007_000L)!!.fixQuality)
    }

    @Test
    fun applies3dLeverArmAcrossPortraitLandscapePitchedAndReversedPoses() {
        val baseFix = RtkFix(
            latitude = 42.360000000,
            longitude = 1.775000000,
            orthometricAltM = 1000.0,
            geoidSepM = 50.0,
            ellipsoidalAltM = 1050.0,
            fixQuality = RtkFixQuality.RTK_FIX,
            satellites = 18,
            hdop = 0.7,
            diffAgeSec = 1.0,
            sigmaLatM = 0.01,
            sigmaLonM = 0.01,
            sigmaAltM = 0.02,
            horizontalAccuracyM = 0.014,
            verticalAccuracyM = 0.02,
            utcTimeStr = "120000",
            receivedElapsedMs = 1000L,
            receivedWallMs = 1_700_000_000_000L,
        )
        val profile = LeverArmProfile(
            id = "test",
            name = "Test",
            antennaAboveLensMm = 135.0,
            lensRightOfAntennaMm = 0.0,
            lensForwardOfAntennaMm = 35.0,
        )

        // 1. Portrait upright facing North: X_body=East, Y_body=Up, -Z_body=North
        val s = sqrt(0.5f)
        val uprightNorth = LeverArmMath.applyLeverArm(baseFix, profile, RtkAltitudeMode.ELLIPSOIDAL, floatArrayOf(s, s, 0f, 0f), 1000L, 1000L)
        assertTrue(uprightNorth.leverArmApplied)
        assertEquals(1050.0 - 0.135, uprightNorth.cameraAltitudeM, 1e-4)
        assertTrue(uprightNorth.cameraLatitude > baseFix.latitude) // 35 mm forward = North
        assertEquals(baseFix.longitude, uprightNorth.cameraLongitude, 1e-9)

        // 2. Portrait yawed 180 deg facing South: -Z_body=South, Y_body=Up
        val uprightSouth = LeverArmMath.applyLeverArm(baseFix, profile, RtkAltitudeMode.ELLIPSOIDAL, floatArrayOf(0f, 0f, s, s), 1000L, 1000L)
        assertEquals(1050.0 - 0.135, uprightSouth.cameraAltitudeM, 1e-4)
        assertTrue(uprightSouth.cameraLatitude < baseFix.latitude) // 35 mm forward = South

        // 3. Landscape rolled 90 deg CCW facing North: X_body=Up, Y_body=West, -Z_body=North
        val landscapeRoll = LeverArmMath.applyLeverArm(baseFix, profile, RtkAltitudeMode.ORTHOMETRIC, floatArrayOf(0.5f, 0.5f, -0.5f, 0.5f), 1000L, 1000L)
        assertEquals(1000.0, landscapeRoll.cameraAltitudeM, 1e-4) // orthometric base alt + 0 vertical offset
        assertTrue(landscapeRoll.cameraLongitude > baseFix.longitude) // camera is 135 mm East of antenna
        assertTrue(landscapeRoll.cameraLatitude > baseFix.latitude)   // camera is 35 mm North

        // 4. Nadir (pitched 90 deg down, identity quaternion): X=East, Y=North, -Z=Down
        val nadir = LeverArmMath.applyLeverArm(baseFix, profile, RtkAltitudeMode.ELLIPSOIDAL, floatArrayOf(1f, 0f, 0f, 0f), 1000L, 1000L)
        assertEquals(1050.0 - 0.035, nadir.cameraAltitudeM, 1e-4)
        assertTrue(nadir.cameraLatitude < baseFix.latitude) // camera is 135 mm South of antenna
    }

    @Test
    fun interpolatesFixWithLatencyAndRejectsStaleGaps() {
        fun sample(elapsed: Long, lat: Double, q: RtkFixQuality) = RtkFix(
            latitude = lat,
            longitude = 1.775,
            orthometricAltM = 1000.0,
            geoidSepM = 50.0,
            ellipsoidalAltM = 1050.0,
            fixQuality = q,
            satellites = 16,
            hdop = 0.8,
            diffAgeSec = 1.0,
            sigmaLatM = 0.01,
            sigmaLonM = 0.01,
            sigmaAltM = 0.02,
            horizontalAccuracyM = if (q == RtkFixQuality.RTK_FIX) 0.015 else 0.25,
            verticalAccuracyM = if (q == RtkFixQuality.RTK_FIX) 0.025 else 0.40,
            utcTimeStr = "120000",
            receivedElapsedMs = elapsed,
            receivedWallMs = 1_700_000_000_000L + elapsed,
        )

        val samples = listOf(
            sample(1080L, 42.0000, RtkFixQuality.RTK_FIX),
            sample(1280L, 42.0010, RtkFixQuality.RTK_FLOAT),
        )
        // Shot at 1100 ms + 80 ms latency = 1180 ms -> midpoint between 1080 and 1280 -> 42.0005, conservative FLOAT
        val mid = LeverArmMath.interpolateFix(samples, targetElapsedMs = 1100L, latencyCompensationMs = 80L)
        assertNotNull(mid)
        assertEquals(42.0005, mid!!.latitude, 1e-8)
        assertEquals(RtkFixQuality.RTK_FLOAT, mid.fixQuality)
        assertEquals(0.25, mid.horizontalAccuracyM, 1e-6)

        // Stale sample far beyond fallback age -> null
        val stale = LeverArmMath.interpolateFix(samples, targetElapsedMs = 10_000L, latencyCompensationMs = 80L)
        assertNull(stale)
    }

    @Test
    fun injectsValidApp1XmpPacketAndReplacesExistingXmp() {
        val dummyJpeg = ByteArrayOutputStream().apply {
            write(byteArrayOf(0xFF.toByte(), 0xD8.toByte())) // SOI
            write(byteArrayOf(0xFF.toByte(), 0xE0.toByte(), 0x00, 0x06, 0x4A, 0x46, 0x49, 0x46)) // minimal APP0
            write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x00, 0x04, 0x01, 0x02)) // SOS
            write(byteArrayOf(0x11, 0x22, 0xFF.toByte(), 0xD9.toByte())) // entropy + EOI
        }.toByteArray()

        val pose = RtkCameraPose(
            cameraLatitude = 42.360123456,
            cameraLongitude = 1.775987654,
            cameraAltitudeM = 1095.4321,
            antennaLatitude = 42.360123400,
            antennaLongitude = 1.775987600,
            antennaEllipsoidalAltM = 1095.5671,
            antennaOrthometricAltM = 1045.7671,
            fixQuality = RtkFixQuality.RTK_FIX,
            horzAccuracyM = 0.014,
            vertAccuracyM = 0.022,
            satellites = 19,
            quatW = 1f, quatX = 0f, quatY = 0f, quatZ = 0f,
            yawDeg = 10.0, pitchDeg = -5.0, rollDeg = 1.0,
            leverArmApplied = true,
            profileName = "HaX 1",
            leverUpMm = 135.0, leverRightMm = 0.0, leverFwdMm = 35.0,
            altitudeMode = RtkAltitudeMode.ELLIPSOIDAL,
            capturedElapsedMs = 1000L,
            capturedWallMs = 1_700_000_000_000L,
        )

        val xmp1 = RtkMetadataWriter.buildXmpXml(pose)
        val out1 = RtkMetadataWriter.injectXmpIntoJpeg(dummyJpeg, xmp1)
        assertEquals(0xFF.toByte(), out1[0])
        assertEquals(0xD8.toByte(), out1[1])
        assertEquals(0xFF.toByte(), out1[out1.size - 2])
        assertEquals(0xD9.toByte(), out1[out1.size - 1])

        val str1 = out1.toString(Charsets.UTF_8)
        assertTrue(str1.contains("""Camera:GPSXYAccuracy="0.0140""""))
        assertTrue(str1.contains("""Camera:GPSZAccuracy="0.0220""""))
        assertTrue(str1.contains("""drone-dji:RtkFlag="50""""))
        assertTrue(str1.contains("""mosaicearth:VerticalCrs="EPSG:4979""""))

        // Re-injecting replaces old XMP packet rather than duplicating
        val out2 = RtkMetadataWriter.injectXmpIntoJpeg(out1, RtkMetadataWriter.buildXmpXml(pose.copy(horzAccuracyM = 0.019)))
        val str2 = out2.toString(Charsets.UTF_8)
        assertFalse(str2.contains("""Camera:GPSXYAccuracy="0.0140""""))
        assertTrue(str2.contains("""Camera:GPSXYAccuracy="0.0190""""))
    }

    @Test
    fun formatsOdmGeoTxtAndSessionRawCsv() {
        val geo = OdmDatasetExporter.formatGeoTxt(
            listOf(
                GeoTxtEntry("IMG_0001.jpg", 1.775987654, 42.360123456, 1095.4321, 0.014, 0.022),
            )
        )
        val geoLines = geo.trim().lines()
        assertEquals("EPSG:4326", geoLines[0])
        assertEquals("IMG_0001.jpg 1.775987654 42.360123456 1095.4321 0 0 0 0.0140 0.0220", geoLines[1])

        val pose = RtkCameraPose(
            cameraLatitude = 42.3601,
            cameraLongitude = 1.7759,
            cameraAltitudeM = 1095.4,
            antennaLatitude = 42.3600,
            antennaLongitude = 1.7758,
            antennaEllipsoidalAltM = 1095.5,
            antennaOrthometricAltM = 1045.7,
            fixQuality = RtkFixQuality.RTK_FIX,
            horzAccuracyM = 0.015,
            vertAccuracyM = 0.024,
            satellites = 18,
            quatW = 0.7f, quatX = 0.7f, quatY = 0f, quatZ = 0f,
            yawDeg = 12.5, pitchDeg = -3.0, rollDeg = 0.5,
            leverArmApplied = true,
            profileName = "HaX 1",
            leverUpMm = 135.0, leverRightMm = 0.0, leverFwdMm = 35.0,
            altitudeMode = RtkAltitudeMode.ELLIPSOIDAL,
            capturedElapsedMs = 2000L,
            capturedWallMs = 1_700_000_002_000L,
        )
        val csv = OdmDatasetExporter.formatSessionRawCsv(listOf(RawCsvEntry("IMG_0001.jpg", pose, 6.2, 18)))
        val csvLines = csv.trim().lines()
        assertTrue(csvLines[0].startsWith("filename,ant_lat,ant_lon,"))
        assertTrue(csvLines[1].startsWith("IMG_0001.jpg,42.360000000,1.775800000,"))
        assertTrue(csvLines[1].endsWith(",6.200,18"))
    }

    @Test
    fun buildsCloudRtkPayloadWithHonestVerticalCrs() {
        fun photo(
            id: String,
            lat: Double? = 42.3601,
            lon: Double? = 1.7759,
            alt: Double? = 1095.4,
            hAcc: Double? = 0.015,
            vAcc: Double? = 0.025,
            fixQ: Int? = RtkFixQuality.RTK_FIX.nmeaCode,
        ) = CaptureMedia(
            id = id,
            projectId = "proj-1",
            kind = MediaKind.PHOTO,
            capturedAt = 1_700_000_000_000L,
            bytes = 250_000L,
            width = 4000,
            height = 3000,
            orientation = 1,
            focalLengthMm = 6.2,
            durationMs = null,
            sharpness = 120.0,
            fingerprint = null,
            selected = true,
            pass = 1,
            gpsLatitude = lat,
            gpsLongitude = lon,
            gpsAltitude = alt,
            gpsHorizontalAccuracy = hAcc,
            gpsVerticalAccuracy = vAcc,
            rtkFixQuality = fixQ,
        )

        fun pose(altMode: RtkAltitudeMode, fixQ: RtkFixQuality = RtkFixQuality.RTK_FIX) = RtkCameraPose(
            cameraLatitude = 42.3602,
            cameraLongitude = 1.7758,
            cameraAltitudeM = 1095.5,
            antennaLatitude = 42.3601,
            antennaLongitude = 1.7757,
            antennaEllipsoidalAltM = 1095.6,
            antennaOrthometricAltM = 1045.8,
            fixQuality = fixQ,
            horzAccuracyM = 0.014,
            vertAccuracyM = 0.022,
            satellites = 18,
            quatW = 1f, quatX = 0f, quatY = 0f, quatZ = 0f,
            yawDeg = 0.0, pitchDeg = 0.0, rollDeg = 0.0,
            leverArmApplied = true,
            profileName = "HaX 1",
            leverUpMm = 135.0, leverRightMm = 0.0, leverFwdMm = 35.0,
            altitudeMode = altMode,
            capturedElapsedMs = 1000L,
            capturedWallMs = 1_700_000_000_000L,
        )

        // Non-RTK photos -> null
        val plain = listOf(
            photo("p1", fixQ = null, hAcc = null, vAcc = null),
            photo("p2", fixQ = null, hAcc = null, vAcc = null),
            photo("p3", fixQ = null, hAcc = null, vAcc = null),
        )
        assertNull(buildCloudRtkPayload(plain))

        // Fewer than 3 RTK photos -> null
        val twoRtk = listOf(photo("p1"), photo("p2"))
        assertNull(buildCloudRtkPayload(twoRtk) { pose(RtkAltitudeMode.ELLIPSOIDAL) })

        // 3 all-ellipsoidal RTK FIX photos -> verticalCrs = EPSG:4979
        val threeRtk = listOf(photo("p1"), photo("p2"), photo("p3"))
        val ellipPayload = buildCloudRtkPayload(threeRtk) { pose(RtkAltitudeMode.ELLIPSOIDAL) }
        assertNotNull(ellipPayload)
        assertEquals("EPSG:4979", ellipPayload!!.verticalCrs)
        assertEquals(3, ellipPayload.rtkGeo.length())
        assertEquals(3, ellipPayload.rtkFixCount)
        assertEquals(3, ellipPayload.rtkAnyCount)
        val firstObj = ellipPayload.rtkGeo.getJSONObject(0)
        assertEquals("p1", firstObj.getString("id"))
        assertEquals(42.3602, firstObj.getDouble("lat"), 1e-8)
        assertEquals(1.7758, firstObj.getDouble("lon"), 1e-8)
        assertEquals(1095.5, firstObj.getDouble("alt"), 1e-4)
        assertEquals(0.014, firstObj.getDouble("horzAcc"), 1e-5)
        assertEquals(0.022, firstObj.getDouble("vertAcc"), 1e-5)
        assertEquals(RtkFixQuality.RTK_FIX.nmeaCode, firstObj.getInt("fixQuality"))

        // Mixed ellipsoidal + orthometric -> verticalCrs must stay null
        val mixedPayload = buildCloudRtkPayload(threeRtk) { media ->
            if (media.id == "p3") pose(RtkAltitudeMode.ORTHOMETRIC, RtkFixQuality.RTK_FLOAT)
            else pose(RtkAltitudeMode.ELLIPSOIDAL, RtkFixQuality.RTK_FIX)
        }
        assertNotNull(mixedPayload)
        assertNull(mixedPayload!!.verticalCrs)
        assertEquals(2, mixedPayload.rtkFixCount)
        assertEquals(3, mixedPayload.rtkAnyCount)

        // Missing sidecar -> verticalCrs must stay null even when DB RTK fields are present
        val noSidecarPayload = buildCloudRtkPayload(threeRtk) { null }
        assertNotNull(noSidecarPayload)
        assertNull(noSidecarPayload!!.verticalCrs)
        assertEquals(3, noSidecarPayload.rtkFixCount)
    }

    @Test
    fun parsesNtripSourcetableAndBuildsValidGgaAndRequests() {
        val rawTable = """
            SOURCETABLE 200 OK
            CAS;ntrip.icgc.cat;2101;ICGC;NTRIP Caster;0;ESP;41.37;2.15;http://icgc.cat
            STR;VRS_CAT;Catalunya VRS;RTCM 3.3;1004(1);2;GPS+GLO+GAL;ICGC;ESP;41.38;2.17;1;1;Spider;none;B;N;9600;
            STR;BELLV;Bellver de Cerdanya;RTCM 3.3;1005(1);2;GPS+GAL;ICGC;ESP;42.37;1.77;0;1;Spider;none;N;N;4800;
            ENDSOURCETABLE
        """.trimIndent()

        // Sort closest to Cerdanya (42.36, 1.775)
        val parsed = NtripProtocol.parseSourcetable(rawTable, refLat = 42.36, refLon = 1.775)
        assertEquals(2, parsed.size)
        assertEquals("BELLV", parsed[0].name)
        assertEquals("VRS_CAT", parsed[1].name)
        assertFalse(parsed[0].nmeaRequired)
        assertTrue(parsed[1].nmeaRequired)
        assertTrue((parsed[0].distanceKm ?: 999.0) < 5.0)
        assertTrue((parsed[1].distanceKm ?: 0.0) > 90.0)

        // Basic auth request formatting
        val req = NtripProtocol.buildMountpointRequest("ntrip.icgc.cat", 2101, "/VRS_CAT", "user", "pass")
        assertTrue(req.startsWith("GET /VRS_CAT HTTP/1.0\r\n"))
        assertTrue(req.contains("Authorization: Basic dXNlcjpwYXNz\r\n"))

        assertEquals(NtripResponseKind.OK_STREAM, NtripProtocol.classifyStatusLine("ICY 200 OK"))
        assertEquals(NtripResponseKind.OK_STREAM, NtripProtocol.classifyStatusLine("HTTP/1.1 200 OK"))
        assertEquals(NtripResponseKind.SOURCETABLE, NtripProtocol.classifyStatusLine("SOURCETABLE 200 OK"))
        assertEquals(NtripResponseKind.UNAUTHORIZED, NtripProtocol.classifyStatusLine("HTTP/1.1 401 Unauthorized"))

        // Round-trip NMEA GGA -> NmeaParser
        val gga = NtripProtocol.buildNmeaGga(42.360123, 1.775987, ellipsoidalAltM = 1095.5, geoidSepM = 49.8, wallTimeMs = 1_700_000_000_000L)
        assertTrue(NmeaParser.hasValidChecksum(gga.trim()))
        val parsedGga = NmeaParser.parseGga(gga)!!
        assertEquals(42.360123, parsedGga.latitude, 1e-6)
        assertEquals(1.775987, parsedGga.longitude, 1e-6)
        assertEquals(1095.5, parsedGga.orthometricAltM + parsedGga.geoidSepM, 1e-2)
    }

    @Test
    fun splitsFragmentedStreamsAndHandlesUsbSerialProtocols() {
        val splitter = RtkLineSplitter()
        val lines = mutableListOf<String>()
        // Simulate binary RTCM/UBX noise before a split NMEA GGA line across chunks
        val part1 = byteArrayOf(0xD3.toByte(), 0x00, 0x05, 0xFF.toByte(), 'A'.code.toByte()) +
            "\$GNGGA,120000.00,".toByteArray(Charsets.US_ASCII)
        val part2 = "4221.6000,N,00146.5000,E,4,18\r\n2026/11/29 ".toByteArray(Charsets.US_ASCII)
        val part3 = "21:00:00.000 42.36 1.77 1095.0 1 18\n".toByteArray(Charsets.US_ASCII)

        splitter.feed(part1) { lines += it }
        splitter.feed(part2) { lines += it }
        splitter.feed(part3) { lines += it }

        assertEquals(2, lines.size)
        assertEquals("\$GNGGA,120000.00,4221.6000,N,00146.5000,E,4,18", lines[0])
        assertEquals("2026/11/29 21:00:00.000 42.36 1.77 1095.0 1 18", lines[1])

        // FTDI 2-byte status header stripping across multiple 64-byte USB packets
        val rawFtdi = ByteArray(70) { idx ->
            when {
                idx in 0..1 -> 0x01
                idx in 64..65 -> 0x32
                else -> ('A'.code + ((idx - if (idx >= 64) 2 else 0) % 26)).toByte()
            }
        }
        val stripped = UsbSerialProtocol.stripFtdiStatusHeaders(rawFtdi, rawFtdi.size, maxPacketSize = 64)
        assertEquals(62 + 4, stripped.size)
        assertEquals('C'.code.toByte(), stripped[0])
        assertEquals(rawFtdi[66], stripped[62])

        // CDC line coding + chip driver detection + heuristics
        val cdc = UsbSerialProtocol.cdcLineCodingPayload(115200)
        assertArrayEquals(byteArrayOf(0x00, 0xC2.toByte(), 0x01, 0x00, 0x00, 0x00, 0x08), cdc)
        assertEquals(UsbChipDriver.FTDI, UsbSerialProtocol.detectDriver(0x0403, emptyList()))
        assertEquals(UsbChipDriver.CP210X, UsbSerialProtocol.detectDriver(0x10C4, emptyList()))
        assertEquals(UsbChipDriver.CH340, UsbSerialProtocol.detectDriver(0x1A86, emptyList()))
        assertEquals(UsbChipDriver.CDC_ACM, UsbSerialProtocol.detectDriver(0x1546, listOf(2, 10)))
        assertEquals(26 to 0, UsbSerialProtocol.ftdiBaudDivisor(115200))

        assertTrue(GnssDeviceHeuristics.isLikelyGnssName("u-blox ZED-F9P RTK"))
        assertTrue(GnssDeviceHeuristics.isLikelyGnssName("Emlid Reach RX"))
        assertFalse(GnssDeviceHeuristics.isLikelyGnssName("Sony WH-1000XM5"))
    }

    @Test
    fun classifiesMockLocationHonestlyWithoutFakingInternalGpsAsRtk() {
        // Mock provider reporting 1.4 cm accuracy -> RTK FIX
        val mockFix = MockLocationMapper.toRtkFix(
            MockLocationMapper.RawLocationSample(
                lat = 42.3601, lon = 1.7759, altM = 1095.5, hasAlt = true,
                horzAccM = 0.014, vertAccM = 0.024, isMock = true, explicitFixQuality = null,
                satellites = 18, geoidSepM = 49.8, orthoAltM = 1045.7, elapsedMs = 1000L, wallMs = 1000L,
            )
        )
        assertEquals(RtkFixQuality.RTK_FIX, mockFix.fixQuality)

        // Mock provider reporting 22 cm accuracy -> RTK FLOAT
        val mockFloat = MockLocationMapper.toRtkFix(
            MockLocationMapper.RawLocationSample(
                lat = 42.3601, lon = 1.7759, altM = 1095.5, hasAlt = true,
                horzAccM = 0.22, vertAccM = 0.35, isMock = true, explicitFixQuality = null,
                satellites = 14, geoidSepM = null, orthoAltM = null, elapsedMs = 1000L, wallMs = 1000L,
            )
        )
        assertEquals(RtkFixQuality.RTK_FLOAT, mockFloat.fixQuality)

        // Non-mock internal phone GPS MUST NEVER claim RTK FIX/FLOAT even with low reported error
        val internalGps = MockLocationMapper.toRtkFix(
            MockLocationMapper.RawLocationSample(
                lat = 42.3601, lon = 1.7759, altM = 1095.5, hasAlt = true,
                horzAccM = 0.01, vertAccM = 0.02, isMock = false, explicitFixQuality = null,
                satellites = 10, geoidSepM = null, orthoAltM = null, elapsedMs = 1000L, wallMs = 1000L,
            )
        )
        assertEquals(RtkFixQuality.SINGLE, internalGps.fixQuality)
    }

    @Test
    fun roundTripsCustomLeverArmProfilesJson() {
        val original = LeverArmProfile(
            id = "custom_123",
            name = "Pixel 9 + Reach RS3",
            antennaAboveLensMm = 285.0,
            lensRightOfAntennaMm = -12.0,
            lensForwardOfAntennaMm = 42.0,
            latencyCompensationMs = 95L,
        )
        val restored = LeverArmProfile.fromJson(original.toJson())
        assertEquals(original, restored)
    }
}
