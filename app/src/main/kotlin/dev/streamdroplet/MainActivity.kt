package dev.streamdroplet

import android.content.Intent
import android.os.Bundle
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
import dev.streamdroplet.data.AppDatabase
import dev.streamdroplet.data.appSettings
import dev.streamdroplet.domain.Links
import dev.streamdroplet.domain.ParsedText
import dev.streamdroplet.domain.SessionState
import dev.streamdroplet.engine.Engine
import dev.streamdroplet.queue.DownloadService
import dev.streamdroplet.queue.JobRepository
import dev.streamdroplet.queue.Notifications
import dev.streamdroplet.signin.SessionStore
import dev.streamdroplet.signin.SignInActivity
import dev.streamdroplet.storage.Publisher
import dev.streamdroplet.ui.AppNav
import dev.streamdroplet.ui.common.FailureActions
import dev.streamdroplet.ui.common.LocalFailureActions
import dev.streamdroplet.ui.downloads.DownloadsViewModel
import dev.streamdroplet.ui.home.HomeViewModel
import dev.streamdroplet.ui.library.LibraryViewModel
import dev.streamdroplet.ui.review.ReviewViewModel
import dev.streamdroplet.ui.settings.EngineScreenModel
import dev.streamdroplet.ui.sheet.DraftViewModel
import dev.streamdroplet.ui.theme.StreamDropletTheme
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

class MainActivity : ComponentActivity() {
    private val engine by viewModels<EngineScreenModel> {
        viewModelFactory { initializer { EngineScreenModel(Engine.get(applicationContext)) } }
    }
    private val review by viewModels<ReviewViewModel> {
        viewModelFactory {
            initializer {
                val app = applicationContext
                val keys = AppDatabase.get(app).jobs().observeActiveKeys().map { it.toSet() }.distinctUntilChanged()
                ReviewViewModel(
                    keys,
                    enqueue = { group, items -> JobRepository.get(app).enqueueGroup(group, items) },
                    startDownloads = { DownloadService.start(app) },
                    analyze = { Engine.get(app).analyze(it.input) },
                    defaults = { app.appSettings.first().downloads },
                    readWindow = { source, window -> Engine.get(app).loadMore(source.input, window) }
                )
            }
        }
    }
    private val home by viewModels<HomeViewModel> {
        viewModelFactory {
            initializer { HomeViewModel(AppDatabase.get(applicationContext).savedFiles().observeRecent(), review::open) }
        }
    }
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
    private val downloads by viewModels<DownloadsViewModel> {
        viewModelFactory {
            initializer {
                val db = AppDatabase.get(applicationContext)
                val repository = JobRepository.get(applicationContext)
                DownloadsViewModel(
                    dao = db.jobs(),
                    savedFiles = db.savedFiles(),
                    repository = repository,
                    publisher = Publisher(applicationContext, repository),
                    onCancel = { jobId, attempt -> DownloadService.cancel(applicationContext, jobId, attempt) },
                    startDownloads = { DownloadService.start(applicationContext) },
                )
            }
        }
    }
    private val library by viewModels<LibraryViewModel> {
        viewModelFactory {
            initializer {
                LibraryViewModel(
                    AppDatabase.get(applicationContext).savedFiles(),
                    Publisher(applicationContext, JobRepository.get(applicationContext))
                )
            }
        }
    }

    private var openDownloads by mutableStateOf(false)
    private var openSettings by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null || (intent.action == Intent.ACTION_SEND && review.screen == null)) route(intent)

        setContent {
            StreamDropletTheme {
                val session by SessionStore.get(applicationContext).state.collectAsState(initial = SessionState.Initial)
                val actions = FailureActions(
                    signedIn = session is SessionState.SignedIn,
                    signIn = ::openSignIn,
                    signInAgain = ::openSignIn,
                    updateEngine = ::updateEngine,
                    editLink = home::requestEdit
                )
                CompositionLocalProvider(LocalFailureActions provides actions) {
                    AppNav(
                        engine, home, draft, downloads, library, review,
                        onCloseReview = ::closeReview,
                        onBatchAdded = {
                            review.close()
                            setIntent(Intent(this, MainActivity::class.java))
                            openDownloads = true
                        },
                        openDownloads = openDownloads,
                        onDownloadsOpened = { openDownloads = false },
                        openSettings = openSettings,
                        onSettingsOpened = { openSettings = false }
                    )
                }
            }
        }
    }

    // The sign-in page returns here. A draft still open checks its link again when the session changes.
    private fun openSignIn() {
        startActivity(Intent(this, SignInActivity::class.java))
    }

    // Settings shows the check's progress and result.
    private fun updateEngine() {
        Engine.get(applicationContext).checkForUpdate()
        openDownloads = false
        openSettings = true
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        route(intent)
    }

    private fun route(intent: Intent) {
        if (intent.getBooleanExtra(EXTRA_UPDATE_ENGINE, false)) {
            intent.removeExtra(EXTRA_UPDATE_ENGINE)
            review.close()
            updateEngine()
            return
        }
        intent.getStringExtra(EXTRA_EDIT_LINK)?.let { link ->
            intent.removeExtra(EXTRA_EDIT_LINK)
            review.close()
            home.requestEdit(link)
            return
        }
        if (intent.action == Intent.ACTION_SEND) {
            val text = Links.parse(intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty())
            // The sheet found a collection behind a link that looked like one item.
            val parsed = if (intent.getBooleanExtra(EXTRA_COLLECTION, false) && text.links.size == 1) {
                ParsedText.collection(text.links.single())
            } else text
            if (!parsed.opensReview) return
            openDownloads = false
            home.onSheetDismiss()
            library.onSheetDismiss()
            downloads.onSheetDismiss()
            draft.close()
            review.open(parsed)
        } else if (intent.getStringExtra(Notifications.EXTRA_OPEN_TAB) == Notifications.TAB_DOWNLOADS) {
            review.close()
            openDownloads = true
        }
    }

    companion object {
        internal const val EXTRA_EDIT_LINK = "edit_link"
        internal const val EXTRA_COLLECTION = "dev.streamdroplet.extra.COLLECTION"
        internal const val EXTRA_UPDATE_ENGINE = "dev.streamdroplet.extra.UPDATE_ENGINE"
    }

    private fun closeReview() {
        if (review.pop()) return
        review.close()
        if (intent.action == Intent.ACTION_SEND) {
            setIntent(Intent(this, MainActivity::class.java))
            moveTaskToBack(true)
        }
    }
}
