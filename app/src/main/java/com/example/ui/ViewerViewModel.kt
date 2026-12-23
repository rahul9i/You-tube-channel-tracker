package com.example.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.ChannelInputParser
import com.example.data.LocalChannelStore
import com.example.data.SortMode
import com.example.data.TrackedChannel
import com.example.data.YouTubePublicFetcher
import com.example.ui.theme.ChannelAccentHexOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

data class ViewerUiState(
    val isInitialized: Boolean = false,
    val channels: List<TrackedChannel> = emptyList(),
    val searchQuery: String = "",
    val sortMode: SortMode = SortMode.SUBS,
    val isRefreshingAll: Boolean = false,
    val isAddingChannels: Boolean = false,
    val selectedChannelKey: String? = null,
    val snackbarMessage: String? = null
) {
    val selectedChannel: TrackedChannel?
        get() = selectedChannelKey?.let { key -> channels.firstOrNull { it.key == key } }

    val filteredChannels: List<TrackedChannel>
        get() {
            val q = searchQuery.trim().lowercase()
            val matching = if (q.isEmpty()) {
                channels
            } else {
                channels.filter { ch ->
                    ch.displayName.lowercase().contains(q) ||
                        ch.displayHandle.lowercase().contains(q) ||
                        ch.originalInput.lowercase().contains(q)
                }
            }
            return when (sortMode) {
                SortMode.SUBS -> matching.sortedWith(
                    compareByDescending<TrackedChannel> { it.subscriberCount ?: -1L }
                        .thenByDescending { it.combinedRecentViews ?: -1L }
                        .thenByDescending { it.addedAtMs }
                )
                SortMode.LATEST_VIEWS -> matching.sortedWith(
                    compareByDescending<TrackedChannel> { it.combinedRecentViews ?: -1L }
                        .thenByDescending { it.subscriberCount ?: -1L }
                )
                SortMode.RECENT -> matching.sortedByDescending { it.addedAtMs }
            }
        }

    val totalSubscribers: Long?
        get() {
            val counts = channels.mapNotNull { it.subscriberCount }
            return if (counts.isEmpty()) null else counts.sum()
        }

    val totalLatestViews: Long?
        get() {
            val counts = channels.mapNotNull { it.combinedRecentViews }
            return if (counts.isEmpty()) null else counts.sum()
        }
}

class ViewerViewModel @JvmOverloads constructor(
    application: Application,
    private val store: LocalChannelStore = LocalChannelStore(application),
    private val fetcher: YouTubePublicFetcher = YouTubePublicFetcher()
) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(ViewerUiState())
    val uiState: StateFlow<ViewerUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            val saved = store.loadChannels()
            _uiState.update { it.copy(isInitialized = true, channels = saved) }
            if (saved.isNotEmpty()) {
                refreshAll()
            }
        }
    }

    fun updateSearchQuery(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
    }

    fun setSortMode(mode: SortMode) {
        _uiState.update { it.copy(sortMode = mode) }
    }

    fun selectChannel(key: String?) {
        _uiState.update { it.copy(selectedChannelKey = key) }
    }

    fun consumeSnackbar() {
        _uiState.update { it.copy(snackbarMessage = null) }
    }

    fun showMessage(message: String) {
        _uiState.update { it.copy(snackbarMessage = message) }
    }

    fun addChannels(rawInput: String, preferredAccentHex: String? = null, onComplete: (Int) -> Unit = {}) {
        val parsedList = ChannelInputParser.parseMany(rawInput)
        if (parsedList.isEmpty()) {
            showMessage("Enter a valid @handle, YouTube link, or channel ID.")
            onComplete(0)
            return
        }

        val current = _uiState.value.channels
        val existingKeys = current.map { it.key.lowercase() }.toSet()
        val existingInputs = current.map { it.originalInput.lowercase() }.toSet()
        val now = System.currentTimeMillis()

        val newPlaceholders = parsedList.mapIndexedNotNull { idx, ref ->
            val keyLower = ref.canonicalKey.lowercase()
            val inputLower = ref.rawInput.lowercase()
            if (keyLower in existingKeys || inputLower in existingInputs) {
                null
            } else {
                val accent = preferredAccentHex?.takeIf { parsedList.size == 1 }
                    ?: ChannelAccentHexOptions[(current.size + idx) % ChannelAccentHexOptions.size]
                TrackedChannel(
                    key = ref.canonicalKey,
                    originalInput = ref.rawInput,
                    accentHex = accent,
                    addedAtMs = now + idx,
                    isLoading = true
                )
            }
        }

        if (newPlaceholders.isEmpty()) {
            showMessage("All entered channels are already in your list.")
            onComplete(0)
            return
        }

        _uiState.update { state ->
            state.copy(
                channels = newPlaceholders + state.channels,
                isAddingChannels = true
            )
        }
        onComplete(newPlaceholders.size)

        viewModelScope.launch {
            try {
                val semaphore = Semaphore(permits = 3)
                val results = coroutineScope {
                    newPlaceholders.map { placeholder ->
                        async {
                            semaphore.withPermit {
                                placeholder.key to fetcher.fetchChannel(placeholder)
                            }
                        }
                    }.awaitAll()
                }

                _uiState.update { state ->
                    val byOriginalKey = results.toMap()
                    val deduped = mutableListOf<TrackedChannel>()
                    val seenKeys = mutableSetOf<String>()

                    for (ch in state.channels) {
                        val result = byOriginalKey[ch.key]
                        val updated = if (result != null) {
                            result.fold(
                                onSuccess = { it },
                                onFailure = { err ->
                                    ch.copy(
                                        isLoading = false,
                                        errorMessage = err.message ?: "Could not load public stats."
                                    )
                                }
                            )
                        } else {
                            ch
                        }
                        if (seenKeys.add(updated.key.lowercase())) {
                            deduped.add(updated)
                        }
                    }

                    state.copy(
                        channels = deduped,
                        isAddingChannels = false,
                        snackbarMessage = "Added ${newPlaceholders.size} channel(s) to your viewer list."
                    )
                }
                persistCurrentChannels()
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isAddingChannels = false,
                        snackbarMessage = e.message ?: "Could not fetch channels."
                    )
                }
            }
        }
    }

    fun refreshChannel(channelKey: String) {
        val target = _uiState.value.channels.firstOrNull { it.key == channelKey } ?: return
        if (target.isLoading) return

        _uiState.update { state ->
            state.copy(
                channels = state.channels.map {
                    if (it.key == channelKey) it.copy(isLoading = true, errorMessage = null) else it
                }
            )
        }

        viewModelScope.launch {
            try {
                val result = fetcher.fetchChannel(target)
                _uiState.update { state ->
                    val updatedList = state.channels.map { ch ->
                        if (ch.key == channelKey) {
                            result.fold(
                                onSuccess = { it },
                                onFailure = { err ->
                                    ch.copy(
                                        isLoading = false,
                                        errorMessage = err.message ?: "Refresh failed."
                                    )
                                }
                            )
                        } else {
                            ch
                        }
                    }
                    val newSelected = if (state.selectedChannelKey == channelKey) {
                        result.getOrNull()?.key ?: channelKey
                    } else {
                        state.selectedChannelKey
                    }
                    state.copy(channels = updatedList, selectedChannelKey = newSelected)
                }
                persistCurrentChannels()
            } catch (ce: CancellationException) {
                throw ce
            }
        }
    }

    fun refreshAll() {
        val current = _uiState.value.channels
        if (current.isEmpty() || _uiState.value.isRefreshingAll) return

        _uiState.update { state ->
            state.copy(
                isRefreshingAll = true,
                channels = state.channels.map { it.copy(isLoading = true, errorMessage = null) }
            )
        }

        viewModelScope.launch {
            try {
                val semaphore = Semaphore(permits = 3)
                val results = coroutineScope {
                    current.map { ch ->
                        async {
                            semaphore.withPermit {
                                ch.key to fetcher.fetchChannel(ch)
                            }
                        }
                    }.awaitAll()
                }
                val resultMap = results.toMap()

                _uiState.update { state ->
                    val seenKeys = mutableSetOf<String>()
                    val merged = mutableListOf<TrackedChannel>()
                    for (ch in state.channels) {
                        val res = resultMap[ch.key]
                        val updated = if (res != null) {
                            res.fold(
                                onSuccess = { it },
                                onFailure = { err ->
                                    ch.copy(
                                        isLoading = false,
                                        errorMessage = err.message ?: "Refresh failed."
                                    )
                                }
                            )
                        } else {
                            ch.copy(isLoading = false)
                        }
                        if (seenKeys.add(updated.key.lowercase())) {
                            merged.add(updated)
                        }
                    }
                    state.copy(channels = merged, isRefreshingAll = false)
                }
                persistCurrentChannels()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                _uiState.update { state ->
                    state.copy(
                        isRefreshingAll = false,
                        channels = state.channels.map { it.copy(isLoading = false) }
                    )
                }
            }
        }
    }

    fun removeChannel(channelKey: String) {
        val removedName = _uiState.value.channels.firstOrNull { it.key == channelKey }?.displayName ?: "Channel"
        _uiState.update { state ->
            state.copy(
                channels = state.channels.filterNot { it.key == channelKey },
                selectedChannelKey = if (state.selectedChannelKey == channelKey) null else state.selectedChannelKey,
                snackbarMessage = "Removed $removedName."
            )
        }
        viewModelScope.launch {
            persistCurrentChannels()
        }
    }

    private suspend fun persistCurrentChannels() {
        val snapshot = _uiState.value.channels.map { it.copy(isLoading = false) }
        store.saveChannels(snapshot)
    }
}
