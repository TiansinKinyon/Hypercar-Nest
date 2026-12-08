package io.github.hypercar.iap2

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MiAutoVehicleGpsTest {
    private val fix = Iap2VehicleLocation(
        39.0, -86.0, receivedAtMillis = 10_000,
        altitudeMeters = 210.0, speedMetersPerSecond = 12.0, bearingDegrees = 91.0, satellitesUsed = 7,
    )

    @Test fun convertsOnlyFreshCompleteVehicleFixes() {
        val sample = requireNotNull(fix.toMiAutoGps(null, 10_250, 20_250))
        assertEquals(MiAutoVehicleGps(39.0, -86.0, 210.0, 12.0, 91.0, 7, 20_000), sample)
        assertNull(fix.toMiAutoGps(null, 12_000, 22_000))
        assertNull(fix.toMiAutoGps(null, 9_999, 19_999))
        assertNull(fix.copy(altitudeMeters = null).toMiAutoGps(null, 10_000, 20_000))
        assertNull(fix.copy(bearingDegrees = null).toMiAutoGps(null, 10_000, 20_000))
        assertNull(fix.copy(fixQuality = 0).toMiAutoGps(null, 10_000, 20_000))
    }

    @Test fun usesOnlyNearbyFreshWheelSpeedWhenTheFixHasNoSpeed() {
        val withoutSpeed = fix.copy(speedMetersPerSecond = null)
        val speed = requireNotNull(withoutSpeed.toMiAutoGps(Iap2WheelSpeed(4.0, 9_400), 10_000, 20_000))
        assertEquals(4.0, speed.speedMetersPerSecond, 0.0)
        assertNull(withoutSpeed.toMiAutoGps(Iap2WheelSpeed(4.0, 8_900), 10_000, 20_000))
        assertNull(withoutSpeed.toMiAutoGps(Iap2WheelSpeed(4.0, 10_100), 10_000, 20_000))
        assertNull(withoutSpeed.toMiAutoGps(null, 10_000, 20_000))
    }
}
