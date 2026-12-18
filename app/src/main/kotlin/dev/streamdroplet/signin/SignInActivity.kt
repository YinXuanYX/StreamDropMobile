package dev.streamdroplet.signin

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.lifecycleScope
import dev.streamdroplet.R
import dev.streamdroplet.queue.DownloadService
import dev.streamdroplet.queue.JobRepository
import dev.streamdroplet.ui.theme.StreamDropletTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * The Google sign-in page. Once YouTube sets `LOGIN_INFO`, the page exports the cookies into [SessionStore]
 * and clears the WebView, so the WebView cannot rotate the session behind the stored copy.
 */
internal class SignInActivity : ComponentActivity() {
    private enum class Step {
        /** The user is on Google's pages. */
        SIGNING_IN,

        /** YouTube set `LOGIN_INFO`. A last YouTube page load lets it finish setting the session cookies. */
        SETTLING,

        /** The cookies are being exported and stored. */
        SAVING,
    }

    private lateinit var webView: WebView
    private var step = Step.SIGNING_IN
    private var host by mutableStateOf(Uri.parse(SIGN_IN_URL).host.orEmpty())
    private var loading by mutableStateOf(true)
    private var retry by mutableStateOf(false)

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webViewClient = Client()
            loadUrl(SIGN_IN_URL)
        }

        setContent {
            StreamDropletTheme {
                BackHandler { if (webView.canGoBack()) webView.goBack() else finish() }
                SignInPage(host, loading, retry, webView, onClose = ::finish)
            }
        }
    }

    override fun onDestroy() {
        if (isFinishing) clearWebData()
        webView.destroy()
        super.onDestroy()
    }

    private fun save() {
        step = Step.SAVING
        val cookies = CookieManager.getInstance()
        cookies.flush()
        lifecycleScope.launch {
            val exported = CookieExporter.export(cookies, System.currentTimeMillis() / 1000)
            val stored = try {
                SessionStore.get(applicationContext).signIn(exported)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                false
            }
            clearWebData()
            if (stored) {
                retryFailedDownloads()
                setResult(RESULT_OK)
                finish()
            } else {
                retry = true
                step = Step.SIGNING_IN
                webView.loadUrl(SIGN_IN_URL)
            }
        }
    }

    // Runs while this page is still in front, which lets it start the download service.
    private suspend fun retryFailedDownloads() {
        try {
            if (JobRepository.get(applicationContext).retryAfterSignIn() > 0) DownloadService.start(applicationContext)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            // The session is stored either way. The failed rows keep their Retry action.
            Log.w("StreamDroplet", "sign-in retry failed: ${error.javaClass.simpleName}")
        }
    }

    private fun clearWebData() {
        val cookies = CookieManager.getInstance()
        cookies.removeAllCookies { cookies.flush() }
        WebStorage.getInstance().deleteAllData()
        webView.clearCache(true)
        webView.clearFormData()
        webView.clearHistory()
    }

    private inner class Client : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = request.url.scheme != "https"

        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            loading = true
            host = Uri.parse(url).host.orEmpty()
        }

        override fun onPageFinished(view: WebView, url: String) {
            loading = false
            when (step) {
                Step.SIGNING_IN -> if (CookieExporter.hasYouTubeLogin(CookieManager.getInstance())) {
                    step = Step.SETTLING
                    view.loadUrl(ROBOTS_URL)
                }
                Step.SETTLING -> if (url == ROBOTS_URL) save()
                Step.SAVING -> Unit
            }
        }
    }

    private companion object {
        const val SIGN_IN_URL = "https://accounts.google.com/ServiceLogin?service=youtube&continue=https://www.youtube.com/"
        const val ROBOTS_URL = "https://www.youtube.com/robots.txt"
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun SignInPage(host: String, loading: Boolean, retry: Boolean, webView: WebView, onClose: () -> Unit) {
    Scaffold(
        modifier = Modifier.semantics { testTagsAsResourceId = true },
        topBar = { SignInTopBar(host, loading, onClose) }
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .consumeWindowInsets(padding)
                .imePadding()
        ) {
            if (retry) {
                Text(
                    text = stringResource(R.string.signin_retry),
                    style = MaterialTheme.typography.bodyMedium,
                    color = StreamDropletTheme.colors.error.text,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(StreamDropletTheme.colors.error.bg)
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                        .testTag("signin-retry")
                )
            }
            AndroidView(factory = { webView }, modifier = Modifier.fillMaxSize().testTag("signin-webview"))
        }
    }
}

@Composable
private fun SignInTopBar(host: String, loading: Boolean, onClose: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Column(
        Modifier
            .background(scheme.background)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 64.dp)
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            IconButton(onClick = onClose, modifier = Modifier.testTag("signin-close")) {
                Icon(painterResource(R.drawable.ic_clear), stringResource(R.string.signin_close), tint = scheme.onBackground)
            }
            Icon(painterResource(R.drawable.ic_lock), contentDescription = null, tint = scheme.secondary, modifier = Modifier.size(18.dp))
            Column(Modifier.weight(1f).padding(start = 8.dp)) {
                Text(
                    text = stringResource(R.string.signin_title),
                    style = MaterialTheme.typography.titleLarge,
                    color = scheme.onBackground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = host,
                    style = StreamDropletTheme.mono.small,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("signin-host")
                )
            }
        }
        Box(Modifier.fillMaxWidth().height(2.dp)) {
            if (loading) LinearProgressIndicator(Modifier.fillMaxSize().testTag("signin-progress"))
        }
    }
}
