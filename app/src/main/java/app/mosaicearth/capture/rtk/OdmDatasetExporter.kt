package app.mosaicearth.capture.rtk

import app.mosaicearth.capture.CaptureApp
import app.mosaicearth.capture.projects.CaptureMedia
import app.mosaicearth.capture.projects.Project
import org.json.JSONObject
import java.io.OutputStream
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class GeoTxtEntry(
    val filename: String,
    val longitude: Double,
    val latitude: Double,
    val altitudeM: Double,
    val horzAccuracyM: Double,
    val vertAccuracyM: Double,
)

data class RawCsvEntry(
    val filename: String,
    val pose: RtkCameraPose,
    val focalMm: Double?,
    val focal35mm: Int?,
)

object OdmDatasetExporter {
    fun formatGeoTxt(entries: List<GeoTxtEntry>): String = buildString {
        append("EPSG:4326\n")
        for (e in entries) {
            append(
                String.format(
                    Locale.US,
                    "%s %.9f %.9f %.4f 0 0 0 %.4f %.4f\n",
                    e.filename,
                    e.longitude,
                    e.latitude,
                    e.altitudeM,
                    e.horzAccuracyM,
                    e.vertAccuracyM,
                )
            )
        }
    }

    fun formatSessionRawCsv(entries: List<RawCsvEntry>): String = buildString {
        append("filename,ant_lat,ant_lon,ant_h_ellip,ant_h_ortho,cam_lat,cam_lon,cam_alt,alt_mode,fix_quality,sigma_h_m,sigma_v_m,sats,qw,qx,qy,qz,yaw_deg,pitch_deg,roll_deg,lever_up_mm,lever_right_mm,lever_fwd_mm,captured_elapsed_ms,captured_wall_ms,focal_mm,focal_35mm\n")
        for (item in entries) {
            val p = item.pose
            append(
                String.format(
                    Locale.US,
                    "%s,%.9f,%.9f,%.4f,%.4f,%.9f,%.9f,%.4f,%s,%d,%.4f,%.4f,%d,%.6f,%.6f,%.6f,%.6f,%.3f,%.3f,%.3f,%.1f,%.1f,%.1f,%d,%d,%s,%s\n",
                    item.filename,
                    p.antennaLatitude,
                    p.antennaLongitude,
                    p.antennaEllipsoidalAltM,
                    p.antennaOrthometricAltM,
                    p.cameraLatitude,
                    p.cameraLongitude,
                    p.cameraAltitudeM,
                    p.altitudeMode.name,
                    p.fixQuality.nmeaCode,
                    p.horzAccuracyM,
                    p.vertAccuracyM,
                    p.satellites,
                    p.quatW,
                    p.quatX,
                    p.quatY,
                    p.quatZ,
                    p.yawDeg,
                    p.pitchDeg,
                    p.rollDeg,
                    p.leverUpMm,
                    p.leverRightMm,
                    p.leverFwdMm,
                    p.capturedElapsedMs,
                    p.capturedWallMs,
                    item.focalMm?.let { String.format(Locale.US, "%.3f", it) } ?: "",
                    item.focal35mm?.toString() ?: "",
                )
            )
        }
    }

    /**
     * Streams selected photos as `IMG_0001.jpg`, `geo.txt` (EPSG:4326 for NodeODX/WebODM),
     * and `session_raw.csv` (raw antenna + IMU + lever arm data for calibration) into [outStream].
     */
    fun exportProjectOdmZip(
        app: CaptureApp,
        project: Project,
        photos: List<CaptureMedia>,
        outStream: OutputStream,
    ): Int {
        val valid = photos.filter { app.storage.file(it).isFile }
        require(valid.isNotEmpty()) { "No hi ha fotografies seleccionades per exportar." }

        val geoEntries = mutableListOf<GeoTxtEntry>()
        val rawEntries = mutableListOf<RawCsvEntry>()

        ZipOutputStream(outStream.buffered()).use { zos ->
            valid.forEachIndexed { idx, media ->
                val imgName = String.format(Locale.US, "IMG_%04d.jpg", idx + 1)
                val imgFile = app.storage.file(media)
                zos.putNextEntry(ZipEntry(imgName))
                imgFile.inputStream().buffered().use { it.copyTo(zos) }
                zos.closeEntry()

                val sidecarFile = app.storage.rtkSidecarFile(media)
                val pose = if (sidecarFile.isFile) {
                    runCatching { RtkCameraPose.fromJson(JSONObject(sidecarFile.readText())) }.getOrNull()
                } else null

                if (pose != null) {
                    geoEntries += GeoTxtEntry(
                        filename = imgName,
                        longitude = pose.cameraLongitude,
                        latitude = pose.cameraLatitude,
                        altitudeM = pose.cameraAltitudeM,
                        horzAccuracyM = pose.horzAccuracyM,
                        vertAccuracyM = pose.vertAccuracyM,
                    )
                    rawEntries += RawCsvEntry(
                        filename = imgName,
                        pose = pose,
                        focalMm = media.focalLengthMm,
                        focal35mm = media.focalLength35mm,
                    )
                } else if (media.gpsLatitude != null && media.gpsLongitude != null) {
                    geoEntries += GeoTxtEntry(
                        filename = imgName,
                        longitude = media.gpsLongitude,
                        latitude = media.gpsLatitude,
                        altitudeM = media.gpsAltitude ?: 0.0,
                        horzAccuracyM = media.gpsHorizontalAccuracy ?: 3.0,
                        vertAccuracyM = media.gpsVerticalAccuracy ?: 5.0,
                    )
                }
            }

            if (geoEntries.isNotEmpty()) {
                zos.putNextEntry(ZipEntry("geo.txt"))
                zos.write(formatGeoTxt(geoEntries).toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
            if (rawEntries.isNotEmpty()) {
                zos.putNextEntry(ZipEntry("session_raw.csv"))
                zos.write(formatSessionRawCsv(rawEntries).toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
            zos.putNextEntry(ZipEntry("mosaic_project.json"))
            val summary = JSONObject()
                .put("title", project.title)
                .put("scene", project.scene.name)
                .put("photos", valid.size)
                .put("georeferenced", geoEntries.size)
                .put("rtkSamples", rawEntries.size)
                .toString(2)
            zos.write(summary.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        return valid.size
    }
}
