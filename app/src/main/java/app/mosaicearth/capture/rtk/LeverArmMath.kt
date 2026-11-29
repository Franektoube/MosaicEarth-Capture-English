package app.mosaicearth.capture.rtk

import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

object LeverArmMath {
    private const val WGS84_A = 6378137.0
    private const val WGS84_E2 = 0.00669437999014

    /**
     * Converts a unit quaternion [w, x, y, z] (Android TYPE_ROTATION_VECTOR, body->ENU)
     * into a row-major 3x3 rotation matrix R_body_to_enu.
     */
    fun quaternionToRotationMatrix(qw: Float, qx: Float, qy: Float, qz: Float): DoubleArray {
        val norm = sqrt((qw * qw + qx * qx + qy * qy + qz * qz).toDouble()).takeIf { it > 1e-9 } ?: 1.0
        val w = qw / norm
        val x = qx / norm
        val y = qy / norm
        val z = qz / norm

        val xx = x * x
        val yy = y * y
        val zz = z * z
        val xy = x * y
        val xz = x * z
        val yz = y * z
        val wx = w * x
        val wy = w * y
        val wz = w * z

        return doubleArrayOf(
            1.0 - 2.0 * (yy + zz), 2.0 * (xy - wz), 2.0 * (xz + wy),
            2.0 * (xy + wz), 1.0 - 2.0 * (xx + zz), 2.0 * (yz - wx),
            2.0 * (xz - wy), 2.0 * (yz + wx), 1.0 - 2.0 * (xx + yy),
        )
    }

    /**
     * Applies the rigid lever-arm offset [profile] (body frame antenna -> camera) rotated by [quat]
     * onto [fix] to obtain the optical camera center coordinates and attitudes.
     */
    fun applyLeverArm(
        fix: RtkFix,
        profile: LeverArmProfile,
        altitudeMode: RtkAltitudeMode,
        quat: FloatArray?,
        capturedElapsedMs: Long,
        capturedWallMs: Long,
    ): RtkCameraPose {
        val baseAlt = when (altitudeMode) {
            RtkAltitudeMode.ELLIPSOIDAL -> fix.ellipsoidalAltM
            RtkAltitudeMode.ORTHOMETRIC -> fix.orthometricAltM
        }
        val qw = quat?.getOrNull(0) ?: 1f
        val qx = quat?.getOrNull(1) ?: 0f
        val qy = quat?.getOrNull(2) ?: 0f
        val qz = quat?.getOrNull(3) ?: 0f

        val r = quaternionToRotationMatrix(qw, qx, qy, qz)
        // Rear camera optical view direction in body frame is -Z_body
        val fwdE = -r[2]
        val fwdN = -r[5]
        val fwdU = -r[8]
        val yawDeg = ((Math.toDegrees(atan2(fwdE, fwdN)) % 360.0) + 360.0) % 360.0
        val pitchDeg = Math.toDegrees(asin(fwdU.coerceIn(-1.0, 1.0)))
        val rollDeg = Math.toDegrees(atan2(-r[6], r[7]))

        if (profile.isZeroOffset || quat == null) {
            return RtkCameraPose(
                cameraLatitude = fix.latitude,
                cameraLongitude = fix.longitude,
                cameraAltitudeM = baseAlt,
                antennaLatitude = fix.latitude,
                antennaLongitude = fix.longitude,
                antennaEllipsoidalAltM = fix.ellipsoidalAltM,
                antennaOrthometricAltM = fix.orthometricAltM,
                fixQuality = fix.fixQuality,
                horzAccuracyM = fix.horizontalAccuracyM,
                vertAccuracyM = fix.verticalAccuracyM,
                satellites = fix.satellites,
                quatW = qw,
                quatX = qx,
                quatY = qy,
                quatZ = qz,
                yawDeg = yawDeg,
                pitchDeg = pitchDeg,
                rollDeg = rollDeg,
                leverArmApplied = false,
                profileName = profile.name,
                leverUpMm = profile.antennaAboveLensMm,
                leverRightMm = profile.lensRightOfAntennaMm,
                leverFwdMm = profile.lensForwardOfAntennaMm,
                altitudeMode = altitudeMode,
                capturedElapsedMs = capturedElapsedMs,
                capturedWallMs = capturedWallMs,
            )
        }

        val ox = profile.bodyOffsetXMetres
        val oy = profile.bodyOffsetYMetres
        val oz = profile.bodyOffsetZMetres

        val dEast = r[0] * ox + r[1] * oy + r[2] * oz
        val dNorth = r[3] * ox + r[4] * oy + r[5] * oz
        val dUp = r[6] * ox + r[7] * oy + r[8] * oz

        val latRad = Math.toRadians(fix.latitude)
        val sinLat = sin(latRad)
        val cosLat = cos(latRad).coerceAtLeast(1e-6)
        val denom = sqrt(1.0 - WGS84_E2 * sinLat * sinLat)
        val nRadius = WGS84_A / denom
        val mRadius = WGS84_A * (1.0 - WGS84_E2) / (denom * denom * denom)

        val camLat = fix.latitude + Math.toDegrees(dNorth / (mRadius + fix.ellipsoidalAltM))
        val camLon = fix.longitude + Math.toDegrees(dEast / ((nRadius + fix.ellipsoidalAltM) * cosLat))
        val camAlt = baseAlt + dUp

        return RtkCameraPose(
            cameraLatitude = camLat,
            cameraLongitude = camLon,
            cameraAltitudeM = camAlt,
            antennaLatitude = fix.latitude,
            antennaLongitude = fix.longitude,
            antennaEllipsoidalAltM = fix.ellipsoidalAltM,
            antennaOrthometricAltM = fix.orthometricAltM,
            fixQuality = fix.fixQuality,
            horzAccuracyM = fix.horizontalAccuracyM,
            vertAccuracyM = fix.verticalAccuracyM,
            satellites = fix.satellites,
            quatW = qw,
            quatX = qx,
            quatY = qy,
            quatZ = qz,
            yawDeg = yawDeg,
            pitchDeg = pitchDeg,
            rollDeg = rollDeg,
            leverArmApplied = true,
            profileName = profile.name,
            leverUpMm = profile.antennaAboveLensMm,
            leverRightMm = profile.lensRightOfAntennaMm,
            leverFwdMm = profile.lensForwardOfAntennaMm,
            altitudeMode = altitudeMode,
            capturedElapsedMs = capturedElapsedMs,
            capturedWallMs = capturedWallMs,
        )
    }

    /**
     * Interpolates a time-ordered list of [RtkFix] samples at [targetElapsedMs], compensating for
     * NMEA transport latency ([latencyCompensationMs], so physical epoch `t` arrives at `t + latency`).
     * Uses conservative fix quality and accuracy when interpolating between two samples.
     */
    fun interpolateFix(
        samples: List<RtkFix>,
        targetElapsedMs: Long,
        latencyCompensationMs: Long = 80L,
        maxBracketGapMs: Long = 2500L,
        maxFallbackAgeMs: Long = 1500L,
    ): RtkFix? {
        if (samples.isEmpty()) return null
        val t = targetElapsedMs + latencyCompensationMs

        var before: RtkFix? = null
        var after: RtkFix? = null
        for (s in samples) {
            if (s.receivedElapsedMs <= t) {
                if (before == null || s.receivedElapsedMs >= before.receivedElapsedMs) before = s
            }
            if (s.receivedElapsedMs >= t) {
                if (after == null || s.receivedElapsedMs <= after.receivedElapsedMs) after = s
            }
        }

        if (before != null && after != null) {
            if (before.receivedElapsedMs == after.receivedElapsedMs) return before
            val gap = after.receivedElapsedMs - before.receivedElapsedMs
            if (gap in 1..maxBracketGapMs) {
                val u = (t - before.receivedElapsedMs).toDouble() / gap.toDouble()
                val quality = worstFixQuality(before.fixQuality, after.fixQuality)
                return RtkFix(
                    latitude = lerp(before.latitude, after.latitude, u),
                    longitude = lerp(before.longitude, after.longitude, u),
                    orthometricAltM = lerp(before.orthometricAltM, after.orthometricAltM, u),
                    geoidSepM = lerp(before.geoidSepM, after.geoidSepM, u),
                    ellipsoidalAltM = lerp(before.ellipsoidalAltM, after.ellipsoidalAltM, u),
                    fixQuality = quality,
                    satellites = minOf(before.satellites, after.satellites),
                    hdop = maxOf(before.hdop, after.hdop),
                    diffAgeSec = before.diffAgeSec ?: after.diffAgeSec,
                    sigmaLatM = maxOf(before.sigmaLatM, after.sigmaLatM),
                    sigmaLonM = maxOf(before.sigmaLonM, after.sigmaLonM),
                    sigmaAltM = maxOf(before.sigmaAltM, after.sigmaAltM),
                    horizontalAccuracyM = maxOf(before.horizontalAccuracyM, after.horizontalAccuracyM),
                    verticalAccuracyM = maxOf(before.verticalAccuracyM, after.verticalAccuracyM),
                    utcTimeStr = if (u < 0.5) before.utcTimeStr else after.utcTimeStr,
                    receivedElapsedMs = t,
                    receivedWallMs = lerp(before.receivedWallMs.toDouble(), after.receivedWallMs.toDouble(), u).toLong(),
                )
            }
        }

        val nearest = listOfNotNull(before, after).minByOrNull { kotlin.math.abs(it.receivedElapsedMs - t) } ?: return null
        return nearest.takeIf { kotlin.math.abs(it.receivedElapsedMs - t) <= maxFallbackAgeMs }
    }

    fun distance3dMeters(
        aLat: Double,
        aLon: Double,
        aAlt: Double,
        bLat: Double,
        bLon: Double,
        bAlt: Double,
    ): Double {
        val meanLat = Math.toRadians((aLat + bLat) * 0.5)
        val mPerLat = 111132.92 - 559.82 * cos(2.0 * meanLat) + 1.175 * cos(4.0 * meanLat)
        val mPerLon = (111412.84 * cos(meanLat) - 93.5 * cos(3.0 * meanLat)).coerceAtLeast(1.0)
        val dN = (bLat - aLat) * mPerLat
        val dE = (bLon - aLon) * mPerLon
        val dU = bAlt - aAlt
        return hypot(hypot(dN, dE), dU)
    }

    private fun lerp(a: Double, b: Double, t: Double): Double = a + (b - a) * t

    private fun worstFixQuality(a: RtkFixQuality, b: RtkFixQuality): RtkFixQuality {
        fun rank(q: RtkFixQuality): Int = when (q) {
            RtkFixQuality.RTK_FIX -> 4
            RtkFixQuality.RTK_FLOAT -> 3
            RtkFixQuality.DGPS -> 2
            RtkFixQuality.PPS -> 2
            RtkFixQuality.SINGLE -> 1
            RtkFixQuality.ESTIMATED -> 0
            RtkFixQuality.NO_FIX -> -1
        }
        return if (rank(a) <= rank(b)) a else b
    }
}
