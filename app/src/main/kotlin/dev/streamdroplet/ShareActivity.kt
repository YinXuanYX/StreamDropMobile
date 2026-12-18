package dev.streamdroplet

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.streamdroplet.domain.Links
import dev.streamdroplet.domain.ParsedText
import dev.streamdroplet.domain.SessionState
import dev.streamdroplet.engine.Engine
import dev.streamdroplet.queue.DownloadService
import dev.streamdroplet.queue.JobRepository
import dev.streamdroplet.signin.SessionStore
import dev.streamdroplet.signin.SignInActivity
import dev.streamdroplet.ui.common.FailureActions
import dev.streamdroplet.ui.common.LocalFailureActions
import dev.streamdroplet.ui.sheet.DownloadSheet
import dev.streamdroplet.ui.sheet.DraftViewModel
import dev.streamdroplet.ui.theme.StreamDropletTheme

class ShareActivity : ComponentActivity() {
    private var parsed by mutableStateOf(ParsedText(emptyList()))
    private val draft by viewModels<DraftViewModel> {
        viewModelFactory {
            initializer {
                DraftViewModel(
                    Engine.get(applicationContext),
                    JobRepository.get(applicationContext),
                    SessionStore.get(applicationContext).state
                ) { DownloadService.start(applicationContext) }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (routeShare(intent)) return

        setContent {
            StreamDropletTheme {
                val session by SessionStore.get(applicationContext).state.collectAsState(initial = SessionState.Initial)
                val actions = FailureActions(
                    signedIn = session is SessionState.SignedIn,
                    signIn = ::openSignIn,
                    signInAgain = ::openSignIn,
                    updateEngine = ::updateEngineInApp,
                    editLink = ::editInApp
                )
                CompositionLocalProvider(LocalFailureActions provides actions) {
                    DownloadSheet(
                        parsed,
                        draft,
                        onDismiss = {
                            draft.close()
                            finish()
                        },
                        onAdded = { Toast.makeText(this, R.string.added_to_downloads, Toast.LENGTH_SHORT).show() },
                        onOpenCollection = { source -> openInApp(source.input, collection = true) }
                    )
                }
            }
        }
    }

    // The sign-in page returns here. A draft still open checks its link again when the session changes.
    private fun openSignIn() {
        startActivity(Intent(this, SignInActivity::class.java))
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        routeShare(intent)
    }

    private fun editInApp(link: String) {
        startActivity(Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_EDIT_LINK, link))
    }

    // The app's Settings runs the check and shows its result.
    private fun updateEngineInApp() {
        startActivity(Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_UPDATE_ENGINE, true))
    }

    private fun routeShare(intent: Intent): Boolean {
        val text = if (intent.action == Intent.ACTION_SEND) intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString() else null
        val incoming = Links.parse(text.orEmpty())
        if (!incoming.opensReview) {
            parsed = incoming
            return false
        }
        openInApp(text, collection = false)
        return true
    }

    private fun openInApp(text: String?, collection: Boolean) {
        startActivity(Intent(this, MainActivity::class.java).apply {
            action = Intent.ACTION_SEND
            putExtra(Intent.EXTRA_TEXT, text)
            if (collection) putExtra(MainActivity.EXTRA_COLLECTION, true)
        })
        finish()
    }
}
