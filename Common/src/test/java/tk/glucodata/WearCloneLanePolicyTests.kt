package tk.glucodata

import org.junit.Assert.*
import org.junit.Test

class WearCloneLanePolicyTests {
    private val now = 123456000L
    private fun allowed(
        clone: Boolean = false,
        proof: Long? = now,
        timestamp: Long = now / 1000L,
        profile: Boolean = true,
        clock: Long = now,
    ) = WearCloneLanePolicy.allows(clone, proof, timestamp, clock, 330000L, profile)

    @Test fun exactAcceptedLaneIsIndependentOfPrimarySelection() {
        assertTrue(allowed())
        assertFalse(allowed(proof = null))
        assertTrue(allowed(proof = now - 60_000L, timestamp = now / 1000L - 60))
    }

    @Test fun cloneAndPeerReplayNeverGrantSource() {
        assertFalse(allowed(clone = true))
        assertFalse(allowed(timestamp = now / 1000L - 60))
        assertFalse(allowed(timestamp = now / 1000L + 60))
    }

    @Test fun handbackOrMissingProfileCannotPublish() {
        assertFalse(allowed(proof = null))
        assertFalse(allowed(profile = false))
    }

    @Test fun oldAndFutureSamplesAreNotLiveEvenOnReconnect() {
        assertFalse(allowed(clock = now + 330001L))
        assertTrue(allowed(clock = now + 330000L))
        assertFalse(allowed(clock = now - 15001L))
    }
}
