package dev.streamdroplet.domain

data class LinkReviewState(
    private val parsed: ParsedText,
    val defaults: DownloadDefaults = DownloadDefaults(),
    val output: OutputChoice = defaults.reviewChoice()
) {
    val rows: List<ParsedLine> get() = parsed.lines
    val sources = parsed.links.filter { it.kind == SourceKind.ITEM }
    val repeats: Int get() = parsed.repeats
    val notLinks: Int get() = parsed.notLinks
    val playlists: Int get() = parsed.links.size - sources.size
    val requests = sources.map { source ->
        DownloadRequest(source = source, output = output, streams = null, embedCover = defaults.embedCover(output))
    }

    fun pending(activeKeys: Set<String>): List<DownloadRequest> = requests.filterNot { Requests.activeKey(it) in activeKeys }

    fun remove(key: SourceKey): LinkReviewState = copy(parsed = ParsedText(rows.filterNot {
        it is ParsedLine.Link && it.source.kind == SourceKind.ITEM && it.source.key == key
    }))
}
