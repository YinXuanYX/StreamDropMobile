package dev.streamdroplet.engine

import dev.streamdroplet.domain.Failure
import dev.streamdroplet.domain.FailureKind
import dev.streamdroplet.domain.Failures

/** The engine could not initialize or start its process. */
internal class EngineUnavailableException(cause: Throwable) : Exception(cause.message ?: cause.javaClass.name, cause)

/** An analysis returned an item with no formats. The message is the output to classify. */
internal class NoFormatsException(output: String) : Exception(output)

/** Classifies an analysis, download, or publication error. The detail is redacted before anything stores it. */
internal fun Engine.failureOf(error: Throwable, signedIn: Boolean): Failure {
    val output = error.message ?: error.javaClass.name
    return if (error is EngineUnavailableException) {
        Failures.of(FailureKind.ENGINE_UNAVAILABLE, output, signedIn, appRoots())
    } else {
        Failures.classify(output, signedIn, appRoots())
    }
}
