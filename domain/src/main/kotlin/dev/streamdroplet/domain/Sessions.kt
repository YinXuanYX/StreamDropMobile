package dev.streamdroplet.domain

/** The YouTube session. [revision] grows by one on every sign-in and sign-out, so work keyed by it goes stale. */
sealed interface SessionState {
    val revision: Long

    data class SignedOut(override val revision: Long) : SessionState
    data class SignedIn(override val revision: Long, val signedInAt: Long) : SessionState

    fun signIn(at: Long): SignedIn = SignedIn(revision + 1, at)

    /** Signing out twice is one sign-out, so the revision moves only when a session ends. */
    fun signOut(): SignedOut = when (this) {
        is SignedIn -> SignedOut(revision + 1)
        is SignedOut -> this
    }

    companion object {
        val Initial: SessionState = SignedOut(0)
    }
}
