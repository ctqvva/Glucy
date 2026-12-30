package tk.glucodata.warmup

/** Stable bits shared by settings backup, Wear sync and historical exclusions. Never reuse a bit. */
enum class WarmupOutput(val bit: Int) {
    NIGHTSCOUT(1 shl 0),
    LIBREVIEW(1 shl 1),
    WEB_SERVER(1 shl 2),
    HEALTH_CONNECT(1 shl 3),
    DEXCOM_SHARE(1 shl 4),
    SYAI(1 shl 5),
    LUMIFLEX(1 shl 6),
    OUTBOUND_API(1 shl 7),
    XDRIP(1 shl 8),
    XDRIP_FOLLOWER(1 shl 9),
    PATCHED_LIBRE(1 shl 10),
    JUGGLUCO(1 shl 11),
    WEAR_INT(1 shl 12),
    GADGETBRIDGE(1 shl 13),
    GARMIN(1 shl 14);

    fun inMask(mask: Int) = mask and bit != 0

    companion object {
        // The same timeline records whether the app withheld local readings and alerts.
        const val LOCAL = 1 shl 15
        @JvmField val ALL = entries.fold(0) { mask, output -> mask or output.bit }
    }
}
