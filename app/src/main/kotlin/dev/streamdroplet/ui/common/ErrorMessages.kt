package dev.streamdroplet.ui.common

import androidx.annotation.StringRes
import androidx.compose.runtime.staticCompositionLocalOf
import dev.streamdroplet.R
import dev.streamdroplet.domain.FailureKind
import dev.streamdroplet.domain.NextAction

/** Where a failure shows. A link check offline reads differently from a download that lost its network. */
internal enum class FailureSource { ANALYSIS, DOWNLOAD }

/**
 * Recovery actions that leave the screen showing the failure. A null handler means its screen is not built yet, and the
 * failure shows Retry in its place. [updateEngine] runs the Settings update check. Retry and Choose quality stay with the
 * screen that shows the failure.
 */
internal data class FailureActions(
    val signedIn: Boolean = false,
    val signIn: (() -> Unit)? = null,
    val signInAgain: (() -> Unit)? = null,
    val updateEngine: (() -> Unit)? = null,
    val editLink: ((link: String) -> Unit)? = null,
) {
    /** The action a failure shows, with an unwired one replaced by Retry. */
    fun shown(action: NextAction): NextAction = when (action) {
        NextAction.SIGN_IN -> if (signIn != null) action else NextAction.RETRY
        NextAction.SIGN_IN_AGAIN -> if (signInAgain != null) action else NextAction.RETRY
        NextAction.UPDATE_ENGINE -> if (updateEngine != null) action else NextAction.RETRY
        NextAction.EDIT_LINK -> if (editLink != null) action else NextAction.RETRY
        NextAction.RETRY, NextAction.CHOOSE_QUALITY, NextAction.NONE -> action
    }

    /** Runs an action that leaves the screen, and returns false for the ones the screen handles itself. */
    fun run(action: NextAction, link: String): Boolean {
        when (action) {
            NextAction.SIGN_IN -> signIn?.invoke() ?: return false
            NextAction.SIGN_IN_AGAIN -> signInAgain?.invoke() ?: return false
            NextAction.UPDATE_ENGINE -> updateEngine?.invoke() ?: return false
            NextAction.EDIT_LINK -> editLink?.invoke(link) ?: return false
            NextAction.RETRY, NextAction.CHOOSE_QUALITY, NextAction.NONE -> return false
        }
        return true
    }
}

internal val LocalFailureActions = staticCompositionLocalOf { FailureActions() }

internal object ErrorMessages {
    @StringRes
    fun message(kind: FailureKind, source: FailureSource): Int = when (kind) {
        FailureKind.BOT_CHECK -> R.string.failure_bot_check
        FailureKind.AGE -> R.string.failure_age
        FailureKind.PRIVATE -> R.string.failure_private
        FailureKind.MEMBERS_ONLY -> R.string.failure_members_only
        FailureKind.SESSION_EXPIRED -> R.string.failure_session_expired
        FailureKind.LOGIN_REQUIRED -> R.string.failure_login_required
        FailureKind.LIVE -> R.string.failure_live
        FailureKind.UPCOMING -> R.string.failure_upcoming
        FailureKind.GEO -> R.string.failure_geo
        FailureKind.RATE_LIMIT -> R.string.failure_rate_limit
        FailureKind.REMOVED -> R.string.failure_removed
        FailureKind.DRM -> R.string.failure_drm
        FailureKind.UNSUPPORTED -> R.string.failure_unsupported
        FailureKind.EXTRACTOR -> R.string.failure_extractor
        FailureKind.FORMAT_UNAVAILABLE -> R.string.failure_format_unavailable
        FailureKind.NETWORK -> if (source == FailureSource.ANALYSIS) R.string.failure_network_analysis else R.string.failure_network
        FailureKind.NO_SPACE -> R.string.failure_no_space
        FailureKind.CONVERSION -> R.string.failure_conversion
        FailureKind.ENGINE_UNAVAILABLE -> R.string.failure_engine_unavailable
        FailureKind.UNKNOWN -> R.string.failure_unknown
    }

    /** The button label, or null for [NextAction.NONE]. */
    @StringRes
    fun label(action: NextAction): Int? = when (action) {
        NextAction.SIGN_IN -> R.string.action_sign_in
        NextAction.SIGN_IN_AGAIN -> R.string.action_sign_in_again
        NextAction.UPDATE_ENGINE -> R.string.action_update_engine
        NextAction.RETRY -> R.string.action_retry
        NextAction.CHOOSE_QUALITY -> R.string.action_choose_quality
        NextAction.EDIT_LINK -> R.string.action_edit_link
        NextAction.NONE -> null
    }
}
