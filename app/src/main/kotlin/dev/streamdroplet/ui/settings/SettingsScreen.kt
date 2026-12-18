package dev.streamdroplet.ui.settings

import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.streamdroplet.R
import dev.streamdroplet.data.AppSettings
import dev.streamdroplet.data.updateAppSettings
import dev.streamdroplet.domain.EngineVersion
import dev.streamdroplet.engine.Engine
import dev.streamdroplet.engine.EngineCheck
import dev.streamdroplet.engine.EngineWork
import dev.streamdroplet.ui.components.SdSurfaceCard
import dev.streamdroplet.ui.theme.Accent
import dev.streamdroplet.ui.theme.StreamDropletTheme
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun SettingsScreen(engine: EngineScreen, onCheck: () -> Unit, onUsePrevious: () -> Unit, onBack: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val settings = StreamDropletTheme.settings
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val saveError = stringResource(R.string.settings_save_error)
    val save: ((AppSettings) -> AppSettings) -> Unit = { update ->
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                withContext(NonCancellable) { context.updateAppSettings(update) }
            } catch (error: IOException) {
                Log.w("StreamDroplet", "Could not save settings", error)
                snackbar.showSnackbar(saveError)
            }
        }
    }

    Scaffold(topBar = { SettingsTopBar(onBack) }, snackbarHost = { SnackbarHost(snackbar) }) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .consumeWindowInsets(padding)
                .safeDrawingPadding()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            val current = settings ?: AppSettings()
            SettingsSection(R.string.settings_section_engine) {
                EngineCard(engine, onCheck, onUsePrevious)
            }
            DownloadDefaultsSection(current.downloads, enabled = settings != null) { update ->
                save { it.copy(downloads = update(it.downloads)) }
            }
            AppearanceSection(current, enabled = settings != null, onUpdate = save)
            AccountSection()
        }
    }
}

@Composable
private fun SettingsTopBar(onBack: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(scheme.background)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .heightIn(min = 64.dp)
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        IconButton(onClick = onBack, modifier = Modifier.testTag("settings-back")) {
            Icon(painterResource(R.drawable.ic_arrow_back), stringResource(R.string.navigate_up), tint = scheme.onBackground)
        }
        Text(
            text = stringResource(R.string.settings),
            style = MaterialTheme.typography.titleLarge,
            color = scheme.onBackground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.semantics { heading() }
        )
    }
}

@Composable
private fun EngineCard(engine: EngineScreen, onCheck: () -> Unit, onUsePrevious: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    SdSurfaceCard(Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp), contentPadding = PaddingValues(16.dp)) {
        Row(
            // TalkBack reads the version and status as one item, and again when a check finishes.
            modifier = Modifier
                .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }
                .testTag("engine-version"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(Modifier.size(40.dp).clip(CircleShape).background(scheme.primaryContainer), contentAlignment = Alignment.Center) {
                Icon(painterResource(R.drawable.ic_engine), contentDescription = null, tint = scheme.onPrimaryContainer, modifier = Modifier.size(22.dp))
            }
            FlowRow(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                itemVerticalAlignment = Alignment.CenterVertically
            ) {
                if (engine is EngineScreen.Ready) {
                    Text(
                        text = stringResource(R.string.engine_version, engine.version.value),
                        style = StreamDropletTheme.mono.large,
                        color = scheme.onSurface
                    )
                }
                engine.status()?.let { (text, accent) -> StatusPill(text, accent) }
            }
        }
        if (engine is EngineScreen.Ready) {
            val checking = engine.work == EngineWork.CHECKING || engine.work == EngineWork.WAITING
            FilledTonalButton(
                onClick = onCheck,
                enabled = engine.work == EngineWork.IDLE,
                modifier = Modifier
                    .padding(top = 16.dp)
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("check-engine-update")
            ) {
                if (checking) {
                    CircularProgressIndicator(Modifier.padding(end = 10.dp).size(18.dp), color = LocalContentColor.current, strokeWidth = 2.dp)
                }
                Text(stringResource(if (checking) R.string.engine_checking else R.string.engine_check))
            }
            engine.previous?.let { previous ->
                OutlinedButton(
                    onClick = onUsePrevious,
                    enabled = engine.work == EngineWork.IDLE,
                    modifier = Modifier
                        .padding(top = 8.dp)
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("use-previous-engine")
                ) {
                    Text(stringResource(R.string.engine_use_previous, previous.value))
                }
            }
        }
    }
}

@Composable
private fun StatusPill(text: String, accent: Accent) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = accent.text,
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(accent.bg)
            .padding(horizontal = 10.dp, vertical = 4.dp)
    )
}

@Composable
private fun EngineScreen.status(): Pair<String, Accent>? {
    val colors = StreamDropletTheme.colors
    return when (this) {
        EngineScreen.Starting -> stringResource(R.string.engine_loading) to colors.info
        EngineScreen.Unavailable -> stringResource(R.string.engine_error) to colors.error
        is EngineScreen.Ready -> when (work) {
            EngineWork.WAITING -> stringResource(R.string.engine_waiting) to colors.info
            EngineWork.SWITCHING -> stringResource(R.string.engine_switching) to colors.info
            EngineWork.CHECKING -> null
            EngineWork.IDLE -> when (val check = result) {
                is EngineCheck.Updated -> stringResource(R.string.engine_updated, check.version.value) to colors.success
                is EngineCheck.UpToDate -> stringResource(R.string.engine_up_to_date) to colors.success
                is EngineCheck.CheckUnavailable -> stringResource(R.string.engine_check_unavailable) to colors.warning
                is EngineCheck.Kept -> stringResource(R.string.engine_update_failed, check.version.value) to colors.error
                is EngineCheck.RolledBack -> stringResource(R.string.engine_rolled_back, check.version.value) to colors.success
                is EngineCheck.RollbackFailed -> stringResource(R.string.engine_rollback_failed, check.version.value) to colors.error
                EngineCheck.EngineUnavailable, null -> null
            }
        }
    }
}

internal sealed interface EngineScreen {
    data object Starting : EngineScreen
    data object Unavailable : EngineScreen
    data class Ready(
        val version: EngineVersion,
        val previous: EngineVersion? = null,
        val work: EngineWork = EngineWork.IDLE,
        val result: EngineCheck? = null,
    ) : EngineScreen
}

/** Mirrors [Engine.state]. Checks and rollbacks run in the engine's own scope, so they finish after Settings closes. */
internal class EngineScreenModel(private val engine: Engine) : ViewModel() {
    var state by mutableStateOf<EngineScreen>(EngineScreen.Starting)
        private set

    init {
        viewModelScope.launch {
            engine.state.collect { current ->
                val version = current.version
                state = when {
                    current.unavailable && current.work == EngineWork.IDLE -> EngineScreen.Unavailable
                    version == null -> EngineScreen.Starting
                    else -> EngineScreen.Ready(version, current.previous, current.work, current.result)
                }
            }
        }
        viewModelScope.launch {
            try {
                engine.ready()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.e("StreamDroplet", "Engine initialization failed", error)
            }
        }
    }

    fun check() {
        engine.checkForUpdate()
    }

    fun usePrevious() {
        engine.usePrevious()
    }
}
