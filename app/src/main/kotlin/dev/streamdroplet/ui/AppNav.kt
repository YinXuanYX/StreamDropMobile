package dev.streamdroplet.ui

import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.streamdroplet.R
import dev.streamdroplet.domain.Jobs.isTerminal
import dev.streamdroplet.ui.components.DropletLogo
import dev.streamdroplet.ui.downloads.DownloadsScreen
import dev.streamdroplet.ui.downloads.DownloadsViewModel
import dev.streamdroplet.ui.home.HomeScreen
import dev.streamdroplet.ui.home.HomeViewModel
import dev.streamdroplet.ui.library.LibraryScreen
import dev.streamdroplet.ui.library.LibraryViewModel
import dev.streamdroplet.ui.review.LinkReview
import dev.streamdroplet.ui.review.PlaylistReview
import dev.streamdroplet.ui.review.Review
import dev.streamdroplet.ui.review.ReviewViewModel
import dev.streamdroplet.ui.review.Submission
import dev.streamdroplet.ui.settings.EngineScreenModel
import dev.streamdroplet.ui.settings.SettingsScreen
import dev.streamdroplet.ui.sheet.DraftViewModel
import dev.streamdroplet.ui.theme.StreamDropletTheme
import kotlinx.coroutines.launch

private enum class Tab(
    @StringRes val label: Int,
    @StringRes val title: Int,
    @DrawableRes val icon: Int,
    @DrawableRes val iconOutlined: Int,
    val tag: String,
) {
    Home(R.string.tab_home, R.string.app_name, R.drawable.ic_home, R.drawable.ic_home_outlined, "tab-home"),
    Downloads(R.string.tab_downloads, R.string.tab_downloads, R.drawable.ic_downloads, R.drawable.ic_downloads_outlined, "tab-downloads"),
    Library(R.string.tab_library, R.string.tab_library, R.drawable.ic_library, R.drawable.ic_library_outlined, "tab-library"),
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun AppNav(
    engine: EngineScreenModel,
    home: HomeViewModel,
    draft: DraftViewModel,
    downloads: DownloadsViewModel,
    library: LibraryViewModel,
    review: ReviewViewModel,
    onCloseReview: () -> Unit,
    onBatchAdded: () -> Unit,
    openDownloads: Boolean,
    onDownloadsOpened: () -> Unit,
    openSettings: Boolean = false,
    onSettingsOpened: () -> Unit = {}
) {
    var tab by rememberSaveable { mutableStateOf(Tab.Home) }
    var settingsOpen by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(openDownloads) {
        if (openDownloads) {
            library.clearSelection()
            tab = Tab.Downloads
            settingsOpen = false
            onDownloadsOpened()
        }
    }
    LaunchedEffect(openSettings) {
        if (openSettings) {
            library.clearSelection()
            settingsOpen = true
            onSettingsOpened()
        }
    }
    LaunchedEffect(home.editRequested) {
        if (home.editRequested) {
            library.clearSelection()
            tab = Tab.Home
            settingsOpen = false
            home.onEditShown()
        }
    }
    val reviewing = review.screen
    BackHandler(enabled = tab == Tab.Library && library.isSelecting && !settingsOpen && reviewing == null) { library.clearSelection() }
    BackHandler(enabled = settingsOpen && reviewing == null) { settingsOpen = false }
    BackHandler(enabled = reviewing != null, onBack = onCloseReview)

    Box(Modifier.semantics { testTagsAsResourceId = true }) {
        if (reviewing != null) {
            LaunchedEffect(review.submission) {
                if (review.submission == Submission.Added) onBatchAdded()
            }
            when (reviewing) {
                is Review.Links -> LinkReview(reviewing.state, review, onCloseReview)
                is Review.Playlist -> PlaylistReview(reviewing.top, review, onCloseReview)
            }
        } else if (settingsOpen) {
            SettingsScreen(engine = engine.state, onCheck = engine::check, onUsePrevious = engine::usePrevious, onBack = { settingsOpen = false })
        } else {
            Tabs(
                tab = tab,
                home = home,
                draft = draft,
                downloads = downloads,
                library = library,
                onSelect = { next ->
                    if (next != tab) library.clearSelection()
                    tab = next
                },
                onOpenSettings = {
                    library.clearSelection()
                    settingsOpen = true
                }
            )
        }
    }
}

@Composable
private fun Tabs(
    tab: Tab,
    home: HomeViewModel,
    draft: DraftViewModel,
    downloads: DownloadsViewModel,
    library: LibraryViewModel,
    onSelect: (Tab) -> Unit,
    onOpenSettings: () -> Unit
) {
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val added = stringResource(R.string.added_to_downloads)
    val activeDownloads = downloads.rows?.count { !it.stage.isTerminal } ?: 0

    Scaffold(
        topBar = {
            if (tab == Tab.Library && library.isSelecting) {
                LibrarySelectionTopBar(
                    selectedCount = library.selectedCount,
                    allVisibleSelected = library.allVisibleSelected,
                    deleting = library.deletion != null,
                    onClose = library::clearSelection,
                    onToggleSelectAll = library::toggleSelectAll,
                    onDelete = library::askToDeleteSelected,
                )
            } else {
                StreamDropletTopBar(
                    tab = tab,
                    showClearFinished = tab == Tab.Downloads && downloads.hasClearable,
                    onClearFinished = downloads::clearFinished,
                    onOpenSettings = onOpenSettings,
                )
            }
        },
        bottomBar = { StreamDropletBottomBar(tab, activeDownloads, onSelect) },
        snackbarHost = {
            SnackbarHost(snackbar, Modifier.testTag("snackbar")) { data ->
                Snackbar { Text(data.visuals.message, Modifier.testTag("snackbar-text")) }
            }
        }
    ) { padding ->
        val content = Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).safeDrawingPadding()
        when (tab) {
            Tab.Home -> HomeScreen(
                model = home,
                draft = draft,
                active = downloads.rows?.firstOrNull { it.showProgress },
                onAdded = { scope.launch { snackbar.showSnackbar(added) } },
                onMessage = { text -> scope.launch { snackbar.showSnackbar(text) } },
                onOpenDownloads = { onSelect(Tab.Downloads) },
                onOpenLibrary = { onSelect(Tab.Library) },
                modifier = content
            )
            Tab.Downloads -> DownloadsScreen(downloads, draft, onMessage = { text -> scope.launch { snackbar.showSnackbar(text) } }, modifier = content)
            Tab.Library -> LibraryScreen(library, draft, onMessage = { text -> scope.launch { snackbar.showSnackbar(text) } }, content)
        }
    }
}

@Composable
private fun StreamDropletTopBar(
    tab: Tab,
    showClearFinished: Boolean,
    onClearFinished: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(scheme.background)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .heightIn(min = 64.dp)
            .padding(start = 16.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (tab == Tab.Home) {
            Icon(DropletLogo, contentDescription = null, tint = StreamDropletTheme.colors.logo, modifier = Modifier.size(28.dp))
        }
        Text(
            text = stringResource(tab.title),
            style = MaterialTheme.typography.titleLarge,
            color = scheme.onBackground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).semantics { heading() },
        )
        if (showClearFinished) {
            TextButton(
                onClick = onClearFinished,
                colors = ButtonDefaults.textButtonColors(contentColor = scheme.onSurfaceVariant),
                modifier = Modifier.heightIn(min = 48.dp).testTag("clear-finished"),
            ) {
                Text(stringResource(R.string.downloads_clear_finished))
            }
        }
        OutlinedIconButton(
            onClick = onOpenSettings,
            border = BorderStroke(1.dp, StreamDropletTheme.colors.hairline),
            colors = IconButtonDefaults.outlinedIconButtonColors(containerColor = scheme.surfaceContainerHigh, contentColor = scheme.onSurface),
            modifier = Modifier.testTag("open-settings"),
        ) {
            Icon(painterResource(R.drawable.ic_settings), stringResource(R.string.settings), Modifier.size(20.dp))
        }
    }
}

@Composable
private fun LibrarySelectionTopBar(
    selectedCount: Int,
    allVisibleSelected: Boolean,
    deleting: Boolean,
    onClose: () -> Unit,
    onToggleSelectAll: () -> Unit,
    onDelete: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val danger = StreamDropletTheme.colors.error.text
    Column(Modifier.fillMaxWidth().background(scheme.surfaceContainerHigh)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                .heightIn(min = 64.dp)
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            IconButton(onClick = onClose, modifier = Modifier.testTag("library-selection-close")) {
                Icon(painterResource(R.drawable.ic_clear), stringResource(R.string.library_selection_close), tint = scheme.onSurface)
            }
            Text(
                text = pluralStringResource(R.plurals.library_selected_count, selectedCount, selectedCount),
                style = MaterialTheme.typography.titleLarge,
                color = scheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).semantics { heading() }.testTag("library-selection-count"),
            )
            TextButton(
                onClick = onToggleSelectAll,
                enabled = !deleting,
                modifier = Modifier.heightIn(min = 48.dp).testTag("library-select-all"),
            ) {
                Text(stringResource(if (allVisibleSelected) R.string.library_clear_selection else R.string.library_select_all))
            }
            IconButton(
                onClick = onDelete,
                enabled = !deleting,
                colors = IconButtonDefaults.iconButtonColors(contentColor = danger),
                modifier = Modifier.testTag("library-delete-selected"),
            ) {
                Icon(painterResource(R.drawable.ic_delete), stringResource(R.string.library_delete_selected))
            }
        }
        HorizontalDivider(thickness = 1.dp, color = StreamDropletTheme.colors.hairline)
    }
}

@Composable
private fun StreamDropletBottomBar(tab: Tab, activeDownloads: Int, onSelect: (Tab) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val itemColors = NavigationBarItemDefaults.colors(
        selectedIconColor = scheme.onPrimaryContainer,
        selectedTextColor = scheme.onPrimaryContainer,
        indicatorColor = scheme.primaryContainer,
        unselectedIconColor = scheme.onSurfaceVariant,
        unselectedTextColor = scheme.onSurfaceVariant,
    )
    Column {
        HorizontalDivider(thickness = 1.dp, color = StreamDropletTheme.colors.hairline)
        NavigationBar(containerColor = scheme.surfaceContainer, tonalElevation = 0.dp) {
            Tab.entries.forEach { item ->
                val selected = item == tab
                NavigationBarItem(
                    selected = selected,
                    onClick = { onSelect(item) },
                    icon = {
                        val icon = painterResource(if (selected) item.icon else item.iconOutlined)
                        if (item == Tab.Downloads && activeDownloads > 0) {
                            BadgedBox(badge = { CountBadge(activeDownloads) }) { Icon(icon, contentDescription = null) }
                        } else {
                            Icon(icon, contentDescription = null)
                        }
                    },
                    label = { Text(stringResource(item.label)) },
                    colors = itemColors,
                    modifier = Modifier.testTag(item.tag)
                )
            }
        }
    }
}

@Composable
private fun CountBadge(count: Int) {
    val description = pluralStringResource(R.plurals.downloads_active, count, count)
    Badge(
        containerColor = StreamDropletTheme.colors.badge,
        contentColor = StreamDropletTheme.colors.onBadge,
        modifier = Modifier.clearAndSetSemantics { contentDescription = description },
    ) {
        Text(count.toString(), style = StreamDropletTheme.mono.small.copy(fontWeight = FontWeight.SemiBold))
    }
}
