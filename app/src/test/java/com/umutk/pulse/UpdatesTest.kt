package com.umutk.pulse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdatesTest {
    private val assets = listOf(
        UpdateArtifact.Asset("Pulse-core-2.5.5.1083.apk", "core", null, 1),
        UpdateArtifact.Asset("Pulse-2.5.5-lite.apk", "lite", null, 1),
        UpdateArtifact.Asset("Pulse-2.5.5.apk", "universal", "sha256:${"a".repeat(64)}", 2),
        UpdateArtifact.Asset("Pulse-2.5.5-32bit.apk", "32bit", "sha256:${"b".repeat(64)}", 3),
    )

    @Test
    fun selects32BitArtifactFor32BitOnlyDevices() {
        assertEquals("32bit", UpdateArtifact.select(assets, supports64Bit = false)?.url)
    }

    @Test
    fun selectsRegularArtifactFor64BitDevices() {
        assertEquals("universal", UpdateArtifact.select(assets, supports64Bit = true)?.url)
    }

    @Test
    fun fallsBackToRegularArtifactWhen32BitVariantIsAbsent() {
        assertEquals("universal", UpdateArtifact.select(assets.filterNot { it.url == "32bit" }, supports64Bit = false)?.url)
    }

    @Test
    fun verifiesGitHubSha256DigestFormatAndValue() {
        val digest = "a".repeat(64)
        assertTrue(UpdateArtifact.sha256Matches("sha256:$digest", digest.uppercase()))
        assertFalse(UpdateArtifact.sha256Matches(digest, digest))
        assertFalse(UpdateArtifact.sha256Matches("sha256:abc", digest))
    }

    @Test
    fun requiresExactNonEmptySignerSets() {
        assertTrue(UpdateArtifact.sameSigners(listOf("a", "b"), listOf("b", "a")))
        assertFalse(UpdateArtifact.sameSigners(listOf("a"), listOf("b")))
        assertFalse(UpdateArtifact.sameSigners(emptyList(), emptyList()))
    }
}
