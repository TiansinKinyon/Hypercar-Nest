package io.github.hypercar.iap2

import io.github.hypercar.bridge.CarLinkBridge
import java.time.ZoneOffset
import kotlin.math.abs

internal data class MiAutoVehicleGps(
    val latitude: Double, val longitude: Double, val altitudeMeters: Double,
    val speedMetersPerSecond: Double, val headingDegrees: Double,
    val satellitesUsed: Int, val timestampMs: Long,
)

internal fun Iap2VehicleLocation.toMiAutoGps(
    vehicleSpeed: Iap2WheelSpeed?, monotonicMs: Long, wallMs: Long,
): MiAutoVehicleGps? {
    val age = monotonicMs - receivedAtMillis
    if (age !in 0 until CarLinkBridge.GPS_MAX_AGE_MS || fixQuality !in 1..6 ||
        latitudeDegrees !in -90.0..90.0 || longitudeDegrees !in -180.0..180.0 ||
        latitudeDegrees == 0.0 && longitudeDegrees == 0.0) return null

    val altitude = altitudeMeters?.takeIf(Double::isFinite) ?: return null
    val heading = bearingDegrees?.takeIf { it >= 0 && it < 360 } ?: return null
    val speed = speedMetersPerSecond ?: vehicleSpeed?.takeIf {
        monotonicMs - it.receivedAtMillis in 0 until CarLinkBridge.GPS_MAX_AGE_MS &&
            abs(it.receivedAtMillis - receivedAtMillis) <= 1_000
    }?.metersPerSecond ?: return null
    if (speed !in 0.0..120.0) return null

    val timestamp = utc?.toInstant(ZoneOffset.UTC)?.toEpochMilli() ?: (wallMs - age)
    return MiAutoVehicleGps(latitudeDegrees, longitudeDegrees, altitude, speed,
        heading, satellitesUsed.coerceIn(0, 128), timestamp)
}
