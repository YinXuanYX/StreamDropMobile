package dev.streamdroplet.domain

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

@JvmInline
value class EngineVersion private constructor(val value: String) : Comparable<EngineVersion> {
    override fun compareTo(other: EngineVersion): Int {
        val dateOrder = value.take(10).compareTo(other.value.take(10))
        if (dateOrder != 0) return dateOrder

        val revision = value.drop(11).trimStart('0')
        val otherRevision = other.value.drop(11).trimStart('0')
        val lengthOrder = revision.length.compareTo(otherRevision.length)
        return if (lengthOrder == 0) revision.compareTo(otherRevision) else lengthOrder
    }

    companion object {
        private val pattern = Regex("[0-9]{4}\\.[0-9]{2}\\.[0-9]{2}(\\.[0-9]+)?")

        fun parse(value: String): EngineVersion? = if (pattern.matches(value)) EngineVersion(value) else null
    }
}

@JvmInline
value class Sha256 private constructor(val value: String) {
    companion object {
        private val pattern = Regex("[0-9a-fA-F]{64}")

        fun parse(value: String): Sha256? = if (pattern.matches(value)) Sha256(value.lowercase()) else null
    }
}

data class EngineRelease(val version: EngineVersion, val digest: Sha256) {
    companion object {
        private const val tagPrefix = "https://github.com/yt-dlp/yt-dlp/releases/tag/"
        private val targetLine = Regex("(^|\\s)\\*?yt-dlp\\s*$")
        private val digestLine = Regex("([0-9a-fA-F]{64})  yt-dlp")

        fun fromRedirect(location: String): EngineVersion? =
            if (location.startsWith(tagPrefix)) EngineVersion.parse(location.removePrefix(tagPrefix)) else null

        fun fromManifest(version: EngineVersion, manifest: String): EngineRelease? {
            val entry = manifest.lineSequence().filter { targetLine.containsMatchIn(it) }.singleOrNull()
                ?: return null
            val digest = digestLine.matchEntire(entry)?.groupValues?.get(1)?.let(Sha256::parse)
                ?: return null
            return EngineRelease(version, digest)
        }
    }
}

/** The engine file kept as `yt-dlp.prev`. Journals written before T33 record no version. */
data class EngineBackup(val digest: Sha256, val version: EngineVersion?)

/** The update transaction's state in `journal.json`. */
sealed interface EngineJournal {
    /** No transaction is running. [previous] describes `yt-dlp.prev` when one was kept. */
    data class Idle(val previous: EngineBackup? = null) : EngineJournal

    /** The candidate is staged. [prior] is set once the live file is backed up. */
    data class Staged(val release: EngineRelease, val prior: EngineBackup? = null) : EngineJournal

    /** The candidate replaced the live file and still needs its probe. */
    data class Swapped(val release: EngineRelease, val prior: EngineBackup) : EngineJournal

    fun encode(): String {
        val fields = buildMap {
            when (val state = this@EngineJournal) {
                is Idle -> {
                    put("state", JsonPrimitive("IDLE"))
                    state.previous?.let { putBackup(it) }
                }
                is Staged -> {
                    put("state", JsonPrimitive("STAGED"))
                    putRelease(state.release)
                    state.prior?.let { putBackup(it) }
                }
                is Swapped -> {
                    put("state", JsonPrimitive("SWAPPED"))
                    putRelease(state.release)
                    putBackup(state.prior)
                }
            }
        }
        return JsonObject(fields).toString()
    }

    companion object {
        /** Returns null for a journal that cannot be read. */
        fun decode(text: String): EngineJournal? {
            val json = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return null
            fun field(name: String): String? = (json[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

            val priorDigest = field("priorSha256")
            val prior = if (priorDigest == null) null else {
                val digest = Sha256.parse(priorDigest) ?: return null
                val version = field("priorTag")?.let { EngineVersion.parse(it) ?: return null }
                EngineBackup(digest, version)
            }
            val state = field("state") ?: return null
            if (state == "IDLE") return Idle(prior)

            val version = field("tag")?.let(EngineVersion::parse) ?: return null
            val digest = field("sha256")?.let(Sha256::parse) ?: return null
            val release = EngineRelease(version, digest)
            return when (state) {
                "STAGED" -> Staged(release, prior)
                "SWAPPED" -> Swapped(release, prior ?: return null)
                else -> null
            }
        }

        private fun MutableMap<String, JsonElement>.putRelease(release: EngineRelease) {
            put("tag", JsonPrimitive(release.version.value))
            put("sha256", JsonPrimitive(release.digest.value))
        }

        private fun MutableMap<String, JsonElement>.putBackup(backup: EngineBackup) {
            put("priorSha256", JsonPrimitive(backup.digest.value))
            backup.version?.let { put("priorTag", JsonPrimitive(it.value)) }
        }
    }
}
