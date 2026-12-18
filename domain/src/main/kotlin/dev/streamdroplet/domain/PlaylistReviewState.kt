package dev.streamdroplet.domain

/** One loaded entry of a collection, in playlist order. Only an [Item] can be selected and downloaded. */
sealed interface PlaylistRow {
    val index: Int
    val title: String?

    data class Item(
        override val index: Int,
        override val title: String?,
        val durationSec: Double?,
        val thumbnailUrl: String?,
        val source: SourceRef
    ) : PlaylistRow

    /** A playlist inside the collection, such as a channel tab. It opens its own review. */
    data class Nested(override val index: Int, override val title: String?, val source: SourceRef) : PlaylistRow

    /** A private, deleted, or unaddressable entry. It shows its placeholder title and never joins the selection. */
    data class Unavailable(override val index: Int, override val title: String?) : PlaylistRow
}

data class PlaylistReviewState(
    val source: SourceRef,
    val title: String?,
    val uploader: String?,
    val rows: List<PlaylistRow>,
    /** Playlist indexes of the selected [PlaylistRow.Item] rows. */
    val selected: Set<Int>,
    val loadedThrough: Int,
    val hasMore: Boolean,
    val defaults: DownloadDefaults = DownloadDefaults(),
    val output: OutputChoice = defaults.reviewChoice()
) {
    val items: List<PlaylistRow.Item> = rows.filterIsInstance<PlaylistRow.Item>()
    val allSelected: Boolean get() = items.isNotEmpty() && items.all { it.index in selected }

    /** The selected items in playlist order, whatever order they were ticked in. */
    val selectedItems: List<PlaylistRow.Item> get() = items.filter { it.index in selected }
    val requests: List<DownloadRequest> get() = selectedItems.map(::request)

    /** The next window of playlist indexes for Load more, or null when the collection has no more entries. */
    val nextWindow: IntRange? get() = if (hasMore) (loadedThrough + 1)..(loadedThrough + Argv.PAGE_SIZE) else null

    fun request(item: PlaylistRow.Item) =
        DownloadRequest(source = item.source, output = output, streams = null, embedCover = defaults.embedCover(output))

    fun pending(activeKeys: Set<String>): List<DownloadRequest> = requests.filterNot { Requests.activeKey(it) in activeKeys }

    fun toggle(index: Int): PlaylistReviewState = when {
        index in selected -> copy(selected = selected - index)
        items.any { it.index == index } -> copy(selected = selected + index)
        else -> this
    }

    fun toggleAll(): PlaylistReviewState = copy(selected = if (allSelected) emptySet() else items.mapTo(mutableSetOf()) { it.index })

    /** Adds the next window. Its new items join the selection only while every earlier item is selected. */
    fun append(page: CollectionInfo): PlaylistReviewState {
        val known = rows.mapNotNull { it.identity }.toMutableSet()
        val added = page.entries.mapNotNull { entry -> entry.row(page).takeIf { row -> row.identity?.let(known::add) ?: true } }
        val joining = if (allSelected) added.filterIsInstance<PlaylistRow.Item>().map { it.index } else emptyList()
        val through = maxOf(loadedThrough, page.loadedThrough)
        return copy(
            rows = rows + added,
            selected = selected + joining,
            loadedThrough = through,
            hasMore = page.isFullPage(through)
        )
    }

    companion object {
        private val placeholderTitle = Regex("""\[(Private|Deleted|Unavailable) video]""", RegexOption.IGNORE_CASE)
        private val unavailableStates = setOf("private", "needs_auth", "subscriber_only", "premium_only")
        private val youtubeVideoId = Regex("[A-Za-z0-9_-]{11}")

        /** Every available item starts selected, and the output starts from [defaults]. */
        fun of(source: SourceRef, info: CollectionInfo, defaults: DownloadDefaults = DownloadDefaults()): PlaylistReviewState {
            val rows = distinct(info.entries.map { it.row(info) })
            return PlaylistReviewState(
                source = source,
                title = info.title,
                uploader = info.uploader,
                rows = rows,
                selected = rows.filterIsInstance<PlaylistRow.Item>().mapTo(mutableSetOf()) { it.index },
                loadedThrough = info.loadedThrough,
                hasMore = info.isFullPage(info.loadedThrough),
                defaults = defaults
            )
        }

        private fun distinct(rows: List<PlaylistRow>): List<PlaylistRow> {
            val known = mutableSetOf<String>()
            return rows.filter { row -> row.identity?.let(known::add) ?: true }
        }

        private fun CollectionInfo.isFullPage(through: Int): Boolean =
            entries.size >= Argv.PAGE_SIZE && (totalCount == null || through < totalCount)

        private fun CollectionEntry.row(collection: CollectionInfo): PlaylistRow {
            val unavailable = availability in unavailableStates || title?.let(placeholderTitle::matches) == true
            val source = listOfNotNull(url, youtubeAddress(collection)).firstNotNullOfOrNull { Links.parse(it).links.singleOrNull() }
            return when {
                source == null || unavailable -> PlaylistRow.Unavailable(index, title)
                isCollection -> PlaylistRow.Nested(index, title, source.copy(kind = SourceKind.COLLECTION))
                else -> PlaylistRow.Item(index, title, durationSec, thumbnailUrl, source)
            }
        }

        // Some YouTube entries carry no usable url, but their ID still names the video. Other sites have no such rule.
        private fun CollectionEntry.youtubeAddress(collection: CollectionInfo): String? {
            val youtube = (extractorKey ?: collection.extractorKey)?.startsWith("Youtube") == true
            return id?.takeIf { youtube && !isCollection && youtubeVideoId.matches(it) }?.let { "https://www.youtube.com/watch?v=$it" }
        }

        private val PlaylistRow.identity: String?
            get() = when (this) {
                is PlaylistRow.Item -> source.key.value
                is PlaylistRow.Nested -> source.key.value
                is PlaylistRow.Unavailable -> null
            }
    }
}
