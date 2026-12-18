package dev.streamdroplet.ui.home

import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import dev.streamdroplet.R
import dev.streamdroplet.data.SavedFileEntity
import dev.streamdroplet.domain.Links
import dev.streamdroplet.domain.ParsedText
import dev.streamdroplet.domain.SourceRef
import kotlinx.coroutines.flow.Flow

internal enum class HomeMessage(@StringRes val text: Int) {
    NOTHING_TO_PASTE(R.string.home_nothing_to_paste),
    NO_LINK(R.string.home_no_link),
}

internal class HomeViewModel(
    val recent: Flow<List<SavedFileEntity>>,
    private val openReview: (ParsedText) -> Unit
) : ViewModel() {
    var text by mutableStateOf("")
        private set
    var message by mutableStateOf<HomeMessage?>(null)
        private set
    var draft by mutableStateOf<ParsedText?>(null)
        private set

    fun onTextChange(value: String) {
        text = value
        message = null
    }

    fun onClear() = onTextChange("")

    fun onPasted(clip: String?) {
        if (clip.isNullOrBlank()) message = HomeMessage.NOTHING_TO_PASTE else onTextChange(clip)
    }

    fun onContinue() {
        val parsed = Links.parse(text)
        draft = null
        message = null
        when {
            parsed.links.isEmpty() -> message = HomeMessage.NO_LINK
            parsed.opensReview -> openReview(parsed)
            else -> draft = parsed
        }
    }

    /** The sheet found a collection behind a link that looked like one item. */
    fun openCollection(source: SourceRef) {
        draft = null
        openReview(ParsedText.collection(source))
    }

    fun onSheetDismiss() {
        draft = null
    }

    /** True from an Edit link until Home shows the link. */
    var editRequested by mutableStateOf(false)
        private set

    /** Puts a failed link in the field so the user can fix it. */
    fun requestEdit(link: String) {
        draft = null
        onTextChange(link)
        editRequested = true
    }

    fun onEditShown() {
        editRequested = false
    }
}
