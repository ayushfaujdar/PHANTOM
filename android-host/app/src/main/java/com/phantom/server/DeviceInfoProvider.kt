package com.phantom.server

/**
 * Source of live device facts for the API routes.
 *
 * The production implementation ([AndroidDeviceInfoProvider]) reads real
 * Android APIs. Unit tests inject a fake so the Ktor routes can be
 * exercised on the JVM without a device or emulator.
 */
interface DeviceInfoProvider {

    /** Current device facts (model, battery, storage, ...). */
    fun getDeviceInfo(): DeviceInfoResponse

    /** Milliseconds since the device booted. */
    fun deviceUptimeMillis(): Long
}
