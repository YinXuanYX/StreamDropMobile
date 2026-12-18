package dev.streamdroplet.domain

import dev.streamdroplet.domain.FailureKind.AGE
import dev.streamdroplet.domain.FailureKind.BOT_CHECK
import dev.streamdroplet.domain.FailureKind.CONVERSION
import dev.streamdroplet.domain.FailureKind.DRM
import dev.streamdroplet.domain.FailureKind.ENGINE_UNAVAILABLE
import dev.streamdroplet.domain.FailureKind.EXTRACTOR
import dev.streamdroplet.domain.FailureKind.FORMAT_UNAVAILABLE
import dev.streamdroplet.domain.FailureKind.GEO
import dev.streamdroplet.domain.FailureKind.LIVE
import dev.streamdroplet.domain.FailureKind.LOGIN_REQUIRED
import dev.streamdroplet.domain.FailureKind.MEMBERS_ONLY
import dev.streamdroplet.domain.FailureKind.NETWORK
import dev.streamdroplet.domain.FailureKind.NO_SPACE
import dev.streamdroplet.domain.FailureKind.PRIVATE
import dev.streamdroplet.domain.FailureKind.RATE_LIMIT
import dev.streamdroplet.domain.FailureKind.REMOVED
import dev.streamdroplet.domain.FailureKind.SESSION_EXPIRED
import dev.streamdroplet.domain.FailureKind.UNKNOWN
import dev.streamdroplet.domain.FailureKind.UNSUPPORTED
import dev.streamdroplet.domain.FailureKind.UPCOMING

enum class FailureKind {
    BOT_CHECK, AGE, PRIVATE, MEMBERS_ONLY, LOGIN_REQUIRED, SESSION_EXPIRED, LIVE, UPCOMING, GEO, RATE_LIMIT, REMOVED,
    DRM, UNSUPPORTED, EXTRACTOR, FORMAT_UNAVAILABLE, NETWORK, NO_SPACE, CONVERSION, ENGINE_UNAVAILABLE, UNKNOWN
}

/** The one recovery a failure offers. */
enum class NextAction { SIGN_IN, SIGN_IN_AGAIN, UPDATE_ENGINE, RETRY, CHOOSE_QUALITY, EDIT_LINK, NONE }

/** A classified failure. [detail] holds at most the last 20 redacted output lines and appears only in Details. */
data class Failure(val kind: FailureKind, val action: NextAction, val detail: String)

object Failures {
    const val DETAIL_LINES = 20

    private val signedHostQuery = Regex("""(https?://[^\s/?'"]*googlevideo\.com/[^\s?'"]*)\?[^\s'"]*""", RegexOption.IGNORE_CASE)
    private val appPath = Regex(
        """(?:/data/user(?:_de)?/\d+|/data/data|/storage/emulated/\d+/Android/data|/sdcard/Android/data)/dev\.streamdroplet(?:\.\w+)*"""
    )
    private val lineBreak = Regex("\r\n|\r|\n")

    private fun pattern(vararg alternatives: String) = Regex(alternatives.joinToString("|"), RegexOption.IGNORE_CASE)

    /** Explicit upstream messages come before HTTP statuses and transport errors, so a bot check beats a 403. */
    private val rules: List<Pair<FailureKind, Regex>> = listOf(
        BOT_CHECK to pattern("confirm you.?re not a bot"),
        AGE to pattern("confirm your age", "age-restricted", "inappropriate for some users"),
        SESSION_EXPIRED to pattern("cookies are no longer valid"),
        PRIVATE to pattern("private video"),
        MEMBERS_ONLY to pattern("members-only", "join this channel"),
        // "This live event will begin in" is upcoming, so it must win over live.
        UPCOMING to pattern("premieres in", "will begin in", "is_upcoming"),
        LIVE to pattern("is_live", "is currently live", "this live event"),
        GEO to pattern("available in your country", "geo.?restrict"),
        DRM to Regex("""\bDRM\b"""),
        LOGIN_REQUIRED to pattern("""--cookies\b.*\blogin\b""", """\blogin\b.*--cookies\b"""),
        REMOVED to pattern("video unavailable", "video is unavailable", "has been removed", "account .* terminated", "does not exist"),
        UNSUPPORTED to pattern("unsupported url"),
        FORMAT_UNAVAILABLE to pattern("requested format is not available"),
        EXTRACTOR to pattern("unable to extract", "failed to extract", "nsig", "signature extraction failed", "please report this issue"),
        NO_SPACE to pattern("no space left on device", "enospc"),
        CONVERSION to pattern("postprocessing:", "conversion failed", "ffmpeg exited"),
        RATE_LIMIT to pattern("http error 429", "too many requests", "rate-limit"),
        NETWORK to pattern(
            """\[errno (?:7|101|110|111|-2)\]""",
            "temporary failure in name resolution",
            "timed out",
            "connection reset",
            "network is unreachable",
            """unable to download (?:webpage|api page)(?!.*http error \d)"""
        ),
        ENGINE_UNAVAILABLE to pattern("cannot run program"),
    )
    private val contentUnavailable = pattern("this content isn.?t available")

    /**
     * Classifies engine output: stderr plus any exception text. Only `ERROR:` lines count when there are any.
     * Warnings never count, so a GVS PO Token notice is never a failure.
     */
    fun classify(output: String, signedIn: Boolean, appRoots: List<String> = emptyList()): Failure =
        of(kindOf(output, signedIn), output, signedIn, appRoots)

    /** A failure the app found itself, such as a failed storage check or an engine that did not start. */
    fun of(kind: FailureKind, output: String, signedIn: Boolean, appRoots: List<String> = emptyList()): Failure =
        Failure(kind, action(kind, signedIn), detail(output, appRoots))

    fun kindOf(output: String, signedIn: Boolean): FailureKind {
        val evidence = evidence(output)
        rules.firstOrNull { (_, regex) -> regex.containsMatchIn(evidence) }?.let { return it.first }
        return if (!signedIn && contentUnavailable.containsMatchIn(evidence)) LOGIN_REQUIRED else UNKNOWN
    }

    /**
     * The text to classify when an analysis returned an item with no formats. `--ignore-no-formats-error` turns the
     * reason into a warning, so warnings count here, and the item's live status names upcoming and live streams.
     */
    fun noFormatsOutput(stderr: String, liveStatus: String?): String {
        val promoted = stderr.lines().joinToString("\n") { line ->
            val trimmed = line.trimStart()
            if (trimmed.startsWith("WARNING:", ignoreCase = true)) "ERROR:" + trimmed.substring("WARNING:".length) else line
        }
        val status = when (liveStatus) {
            "is_upcoming" -> "ERROR: is_upcoming"
            "is_live" -> "ERROR: is_live"
            else -> null
        }
        return listOfNotNull(promoted.takeIf { it.isNotBlank() }, status, "ERROR: No formats found").joinToString("\n")
    }

    /** Whether a failed download goes back in the queue after a sign-in: a YouTube source whose failure asked for one. */
    fun retriesAfterSignIn(kind: FailureKind, source: SourceRef): Boolean =
        source.site == Links.youtubeSite && action(kind, signedIn = false).let { it == NextAction.SIGN_IN || it == NextAction.SIGN_IN_AGAIN }

    fun action(kind: FailureKind, signedIn: Boolean): NextAction = when (kind) {
        BOT_CHECK, AGE -> NextAction.SIGN_IN
        PRIVATE, MEMBERS_ONLY -> if (signedIn) NextAction.NONE else NextAction.SIGN_IN
        SESSION_EXPIRED -> NextAction.SIGN_IN_AGAIN
        LOGIN_REQUIRED, LIVE, GEO, DRM -> NextAction.NONE
        REMOVED, UNSUPPORTED -> NextAction.EDIT_LINK
        FORMAT_UNAVAILABLE -> NextAction.CHOOSE_QUALITY
        EXTRACTOR -> NextAction.UPDATE_ENGINE
        UPCOMING, RATE_LIMIT, NETWORK, NO_SPACE, CONVERSION, ENGINE_UNAVAILABLE, UNKNOWN -> NextAction.RETRY
    }

    /** Removes cookie values, signed query strings, and app paths, which become `<app>`. */
    fun redact(text: String, appRoots: List<String> = emptyList()): String =
        Argv.redact(text, appRoots).replace(signedHostQuery, "$1?<redacted>").replace(appPath, "<app>")

    fun detail(output: String, appRoots: List<String> = emptyList()): String =
        output.split(lineBreak).filter { it.isNotBlank() }.takeLast(DETAIL_LINES).joinToString("\n") { redact(it.trimEnd(), appRoots) }

    private fun evidence(output: String): String {
        // yt-dlp writes "ERROR: \r[download] ..." when an error ends a progress line.
        val lines = output.replace("\r\n", "\n").replace("\r", "").lines().map(String::trim)
            .filter { it.isNotEmpty() && !it.startsWith("WARNING:", ignoreCase = true) }
        return lines.filter { it.startsWith("ERROR:") }.ifEmpty { lines }.joinToString("\n")
    }
}
