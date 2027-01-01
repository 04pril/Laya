package com.music.laya.ui.screens

import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.music.laya.data.model.DetailPage
import com.music.laya.data.model.HomeShelf
import com.music.laya.data.model.ShelfItem

/** An open grid's in-memory state, owned by its navigation entry rather than its layout. */
class ArtistShelfGridState internal constructor(page: DetailPage, val shelf: HomeShelf) {
    private val browseId = page.browseId
    private val sections = page.sections
    private val albumVersions = page.albumVersions
    internal val position = LazyGridState()
    internal var cards by mutableStateOf(shelf.items)
        private set
    internal var needsFirstPage by mutableStateOf(shelf.moreBrowseId != null)
        private set
    internal var next by mutableStateOf(shelf.continuation.takeIf { !needsFirstPage })
        private set
    internal var failed by mutableStateOf(false)
    private val seenTokens = mutableSetOf<String>()

    fun forPage(page: DetailPage): ArtistShelfGridState? =
        takeIf { browseId == page.browseId && sections === page.sections && albumVersions === page.albumVersions }

    internal fun acceptPage(items: List<ShelfItem>, continuation: String?) {
        // The linked first page may carry only part of the landing shelf.
        cards = (if (needsFirstPage) items + cards else cards + items).distinctBy { it.browseId }
        next?.let(seenTokens::add)
        next = continuation?.takeUnless { it in seenTokens }
            ?: shelf.continuation?.takeIf { needsFirstPage && items.isEmpty() }
        needsFirstPage = false
    }
}
