package com.umutk.pulse

import java.security.MessageDigest

internal object UpdateArtifact {
    data class Asset(val name: String, val url: String, val digest: String?, val size: Long)

    fun select(assets: List<Asset>, supports64Bit: Boolean): Asset? {
        val apks = assets.filter { it.name.endsWith(".apk", ignoreCase = true) }
        val preferred = if (supports64Bit) {
            apks.firstOrNull { it.name.matches(Regex("Pulse-[0-9.]+\\.apk")) }
        } else {
            apks.firstOrNull { it.name.matches(Regex("Pulse-[0-9.]+-32bit\\.apk")) }
        }
        return preferred ?: apks.firstOrNull { it.name.matches(Regex("Pulse-[0-9.]+\\.apk")) }
    }

    fun sameSigners(installed: Collection<String>, candidate: Collection<String>): Boolean =
        installed.isNotEmpty() && installed.toSet() == candidate.toSet()

    fun sha256Matches(expected: String?, actual: String): Boolean {
        val expectedHex = expected?.takeIf { it.startsWith("sha256:", ignoreCase = true) }?.substringAfter(':')
            ?.takeIf { it.matches(Regex("[0-9a-fA-F]{64}")) } ?: return false
        return MessageDigest.isEqual(expectedHex.lowercase().toByteArray(), actual.lowercase().toByteArray())
    }
}
