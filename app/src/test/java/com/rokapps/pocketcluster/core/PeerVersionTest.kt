package com.rokapps.pocketcluster.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PeerVersionTest {
    private fun peer(v: String?) = Peer("id", "n", "h", 1, 2, version = v)

    @Test fun sameVersionMatches() = assertFalse(peer("0.10.0").versionDiffers("0.10.0"))
    @Test fun devSuffixIgnored() = assertFalse(peer("0.10.0-dev").versionDiffers("0.10.0"))
    @Test fun differentVersionDiffers() = assertTrue(peer("0.9.0").versionDiffers("0.10.0"))
    @Test fun oldPeerWithoutVersionDiffers() {
        assertTrue(peer(null).versionDiffers("0.10.0"))
        assertEquals("older than v0.10.0", peer(null).versionLabel)
        assertEquals("v0.10.0", peer("0.10.0").versionLabel)
    }
}
