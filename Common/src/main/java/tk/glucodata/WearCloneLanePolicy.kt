package tk.glucodata

/** Source admission, not a sensor handoff. The ordinary follower and the paired
 * WearSync2 path never consult this gate. A missing lane is left untouched. */
internal object WearCloneLanePolicy {
    fun allows(
        clone: Boolean,
        proofMs: Long?,
        nativeSampleSec: Long,
        nowMs: Long,
        maxAgeMs: Long,
        profileReady: Boolean,
    ): Boolean =
        !clone && profileReady && proofMs != null && proofMs > 0L &&
            nativeSampleSec > 0L && proofMs / 1000L == nativeSampleSec &&
            nowMs - proofMs in -15_000L..maxAgeMs
}
