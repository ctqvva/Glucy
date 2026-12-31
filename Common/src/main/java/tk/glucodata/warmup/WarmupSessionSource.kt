package tk.glucodata.warmup

import tk.glucodata.CloneSensorRegistry
import tk.glucodata.Natives
import tk.glucodata.SensorIdentity
import tk.glucodata.SensorVendor
import tk.glucodata.SensorWarmup
import tk.glucodata.drivers.ManagedSensorUiSnapshot
import tk.glucodata.drivers.ottai.OttaiConstants

/** Use the activation clock the driver already publishes, never first contact or first glucose. */
internal fun warmupSession(
    serial: String,
    managed: ManagedSensorUiSnapshot?,
    nativeStartMs: Long = 0L,
    nativeVendor: SensorVendor = SensorVendor.UNKNOWN,
    nowMs: Long = System.currentTimeMillis(),
): WarmupSession? {
    val startMs = managed?.startTimeMs ?: nativeStartMs
    // The discovery horizon does not expire an existing unconfirmed watch decision.
    SensorWarmup.pendingMirrorSession(serial, startMs)?.let { return it }
    if (startMs <= 0L || nowMs - startMs !in 0 until 255 * MINUTE_MS) return null
    if (managed != null && (!managed.readsOverBluetooth || managed.isSensorExpired || !managed.isUiEnabled)) return null
    val vendor = managed?.let { SensorVendor.fromManagedFamily(it.uiFamily) } ?: nativeVendor
    if (vendor == SensorVendor.NIGHTSCOUT || vendor == SensorVendor.UNKNOWN) return null
    val id = SensorIdentity.canonicalSensorId(serial) ?: return null
    if (CloneSensorRegistry.isCloneSensor(serial) || CloneSensorRegistry.isCloneSensor(id)) return null
    val reported = managed?.vendorWarmupMs ?: (Natives.getSensorWarmupMinutesByName(serial).toLong() * MINUTE_MS)
    val duration = vendorWarmupDuration(vendor, reported)
    val aliases = buildSet {
        add(id)
        add(serial)
        addAll(SensorIdentity.resolveRoomQuerySensorIds(id))
        SensorIdentity.resolveNativeSensorName(id)?.let(::add)
        SensorIdentity.resolveRoomStorageSensorId(id)?.let(::add)
    }
    return WarmupSession(id, startMs, duration, aliases)
}

internal fun vendorWarmupDuration(vendor: SensorVendor, reportedMs: Long): Long {
    if (reportedMs in MINUTE_MS..255 * MINUTE_MS) return reportedMs
    return when (vendor) {
        SensorVendor.OTTAI -> OttaiConstants.DEFAULT_PREHEAT_PERIOD_MS
        SensorVendor.SINOCARE -> 120 * MINUTE_MS
        SensorVendor.DEXCOM, SensorVendor.ISENS -> 30 * MINUTE_MS
        else -> 60 * MINUTE_MS
    }
}
