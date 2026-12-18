/**
 * vivimusic Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */
package com.music.vivi.viewmodels

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.music.spotify.Spotify
import com.music.spotify.SpotifyAuth
import com.music.spotify.SpotifyMapper
import com.music.spotify.models.SpotifyPlaylist
import com.music.spotify.models.SpotifyTrack
import com.music.vivi.constants.SpotifySessionKey
import com.music.vivi.db.MusicDatabase
import com.music.vivi.db.entities.ArtistEntity
import com.music.vivi.db.entities.PlaylistEntity
import com.music.vivi.db.entities.PlaylistSongMap
import com.music.vivi.db.entities.Song
import com.music.vivi.db.entities.SongEntity
import com.music.vivi.models.toMediaMetadata
import com.music.innertube.YouTube
import com.music.innertube.models.SongItem
import com.music.vivi.utils.dataStore
import com.music.vivi.utils.reportException
import com.music.vivi.R
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.time.LocalDateTime
import javax.inject.Inject

import com.music.vivi.models.SpotifySession

data class SpotifyImportUiState(
    val isAuthenticated: Boolean = false,
    val accountName: String = "",
    val accountAvatarUrl: String? = null,
    val playlists: List<SpotifyPlaylist> = emptyList(),
    val likedSongsCount: Int = 0,
    val isLoading: Boolean = false,
    val errorMessage: String? = null,
)

data class SpotifyImportProgress(
    val playlistName: String,
    val currentSongIndex: Int,
    val totalSongs: Int,
    val percent: Float,
    val isFinished: Boolean = false
)

private data class PlaylistImportData(
    val title: String,
    val songs: List<Song>,
    val localPlaylistId: String,
    val thumbnailUrl: String?
)

@HiltViewModel
class SpotifyViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val database: MusicDatabase,
) : ViewModel() {

    private val _uiState = MutableStateFlow(SpotifyImportUiState(isLoading = false))
    val uiState: StateFlow<SpotifyImportUiState> = _uiState.asStateFlow()

    private val _importProgress = MutableStateFlow<SpotifyImportProgress?>(null)
    val importProgress: StateFlow<SpotifyImportProgress?> = _importProgress.asStateFlow()

    private var importJob: Job? = null

    /** True once playlists have been successfully fetched at least once this ViewModel lifetime. */
    private var sourcesLoaded = false

    private val json = Json {
        ignoreUnknownKeys = true
    }

    init {
        restoreSession()
    }

    private suspend fun getSession(): SpotifySession? {
        val prefs = context.dataStore.data.first()
        val sessionJson = prefs[SpotifySessionKey]
        return if (!sessionJson.isNullOrBlank()) {
            json.decodeFromString<SpotifySession>(sessionJson)
        } else {
            null
        }
    }

    private suspend fun saveSession(session: SpotifySession) {
        context.dataStore.edit { prefs ->
            prefs[SpotifySessionKey] = json.encodeToString(session)
        }
    }

    private suspend fun ensureAuthenticated(): SpotifySession {
        val session = getSession() ?: throw IllegalStateException("Not connected to Spotify")
        if (session.accessToken != null && session.expiresAt > System.currentTimeMillis() + 60_000L) {
            Spotify.accessToken = session.accessToken
            return session
        }
        return refreshWithCookies(session.spDc, session.spKey.orEmpty())
    }

    private suspend fun refreshWithCookies(spDc: String, spKey: String): SpotifySession =
        withContext(Dispatchers.IO) {
            val token = SpotifyAuth.fetchAccessToken(spDc, spKey).getOrThrow()
            Spotify.accessToken = token.accessToken

            val currentSession = getSession()
            val profile = runCatching { Spotify.me().getOrNull() }.getOrNull()

            val newSession = SpotifySession(
                spDc = spDc,
                spKey = spKey,
                accessToken = token.accessToken,
                expiresAt = token.accessTokenExpirationTimestampMs,
                accountName = profile?.displayName ?: currentSession?.accountName,
                accountAvatarUrl = profile?.images?.firstOrNull()?.url ?: currentSession?.accountAvatarUrl
            )
            saveSession(newSession)
            _uiState.update {
                it.copy(
                    isAuthenticated = true,
                    accountName = newSession.accountName.orEmpty(),
                    accountAvatarUrl = newSession.accountAvatarUrl,
                )
            }
            newSession
        }

    fun restoreSession() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val session = getSession()
                if (session == null || session.spDc.isBlank()) {
                    _uiState.update { it.copy(isAuthenticated = false, isLoading = false) }
                    return@launch
                }

                // Instantly show the cached account on cold start (0ms UI delay)
                _uiState.update {
                    it.copy(
                        isAuthenticated = true,
                        accountName = session.accountName.orEmpty(),
                        accountAvatarUrl = session.accountAvatarUrl,
                        isLoading = !sourcesLoaded
                    )
                }

                // If playlists already loaded in this ViewModel lifetime, no network call needed
                if (sourcesLoaded) {
                    _uiState.update { it.copy(isLoading = false) }
                    return@launch
                }

                if (session.accessToken != null && session.expiresAt > System.currentTimeMillis() + 60_000L) {
                    Spotify.accessToken = session.accessToken
                    loadSources()
                } else {
                    runCatching { refreshWithCookies(session.spDc, session.spKey.orEmpty()) }
                        .onSuccess { loadSources() }
                        .onFailure { error ->
                            if ((error as? Spotify.SpotifyException)?.statusCode == 401) {
                                logout()
                                _uiState.update {
                                    it.copy(
                                        isAuthenticated = false,
                                        isLoading = false,
                                        errorMessage = "Session expired. Please log in again."
                                    )
                                }
                            } else {
                                // Keep cached session on transient network failures
                                _uiState.update {
                                    it.copy(
                                        isLoading = false,
                                        errorMessage = error.message ?: "Failed to refresh Spotify session"
                                    )
                                }
                            }
                        }
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        errorMessage = e.message ?: "Failed to restore session"
                    )
                }
            }
        }
    }

    fun connectWithCookies(spDc: String, spKey: String) {
        if (spDc.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(isLoading = true, errorMessage = null) }
            runCatching { refreshWithCookies(spDc, spKey) }
                .onSuccess { loadSources() }
                .onFailure { error ->
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            errorMessage = error.message ?: "Failed to connect to Spotify"
                        )
                    }
                }
        }
    }

    fun loadSources() {
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(isLoading = true, errorMessage = null) }
            try {
                ensureAuthenticated()

                // Fetch liked songs, first page of playlists, and profile (if missing) in parallel
                coroutineScope {
                    val meDeferred = async {
                        if (_uiState.value.accountName.isBlank()) {
                            Spotify.me().getOrNull()
                        } else null
                    }
                    val likedSongsDeferred = async {
                        Spotify.likedSongs(limit = 1, offset = 0).getOrNull()
                    }
                    val playlistsDeferred = async {
                        spotifyCallWithTokenRetry {
                            Spotify.myPlaylists(limit = 50, offset = 0).getOrNull()
                        }
                    }

                    val meResult = meDeferred.await()
                    val likedSongsResult = likedSongsDeferred.await()
                    val firstPlaylistsPage = playlistsDeferred.await()

                    val playlistsList = mutableListOf<SpotifyPlaylist>()
                    if (firstPlaylistsPage != null) {
                        playlistsList.addAll(firstPlaylistsPage.items)

                        var offset = 50
                        while (offset < firstPlaylistsPage.total) {
                            val nextPage = spotifyCallWithTokenRetry {
                                Spotify.myPlaylists(limit = 50, offset = offset).getOrThrow()
                            }
                            playlistsList.addAll(nextPage.items)
                            offset += 50
                        }
                    }

                    sourcesLoaded = true
                    _uiState.update { current ->
                        current.copy(
                            playlists = playlistsList,
                            likedSongsCount = likedSongsResult?.total ?: current.likedSongsCount,
                            isLoading = false,
                            accountName = meResult?.displayName?.ifBlank { null } ?: current.accountName,
                            accountAvatarUrl = meResult?.images?.firstOrNull()?.url ?: current.accountAvatarUrl
                        )
                    }
                }
            } catch (e: Exception) {
                reportException(e)
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        errorMessage = e.message ?: "Failed to fetch playlists"
                    )
                }
            }
        }
    }

    fun logout() {
        viewModelScope.launch(Dispatchers.IO) {
            context.dataStore.edit { prefs ->
                prefs.remove(SpotifySessionKey)
            }
            Spotify.accessToken = null
            sourcesLoaded = false
            _uiState.update {
                SpotifyImportUiState(
                    isAuthenticated = false,
                    isLoading = false
                )
            }
        }
    }

    private suspend fun <T> spotifyCallWithTokenRetry(block: suspend () -> T): T =
        runCatching { block() }
            .getOrElse { error ->
                if ((error as? Spotify.SpotifyException)?.statusCode != 401) {
                    throw error
                }
                ensureAuthenticated()
                block()
            }

    suspend fun fetchPlaylistTracks(playlistId: String): List<Song> = withContext(Dispatchers.IO) {
        val tracks = mutableListOf<SpotifyTrack>()
        var offset = 0
        val limit = 100
        while (true) {
            val page = spotifyCallWithTokenRetry {
                Spotify.playlistTracks(playlistId, limit = limit, offset = offset).getOrThrow()
            }
            tracks.addAll(page.items.mapNotNull { it.track })
            require(tracks.size == minOf(offset + limit, page.total)) { "Spotify returned an incomplete playlist" }
            offset += limit
            if (offset >= page.total) break
        }

        return@withContext tracks.map { track ->
            Song(
                song = SongEntity(
                    id = "",
                    title = track.name,
                    duration = track.durationMs / 1000,
                    thumbnailUrl = SpotifyMapper.getTrackThumbnail(track),
                ),
                artists = track.artists.map { ArtistEntity(id = "", name = it.name) },
            )
        }
    }

    suspend fun fetchLikedSongsTracks(): List<Song> = withContext(Dispatchers.IO) {
        val tracks = mutableListOf<SpotifyTrack>()
        var offset = 0
        val limit = 50
        while (true) {
            val page = spotifyCallWithTokenRetry {
                Spotify.likedSongs(limit = limit, offset = offset).getOrThrow()
            }
            tracks.addAll(page.items.map { it.track })
            require(tracks.size == minOf(offset + limit, page.total)) { "Spotify returned an incomplete library" }
            offset += limit
            if (offset >= page.total) break
        }

        return@withContext tracks.map { track ->
            Song(
                song = SongEntity(
                    id = "",
                    title = track.name,
                    duration = track.durationMs / 1000,
                    thumbnailUrl = SpotifyMapper.getTrackThumbnail(track),
                ),
                artists = track.artists.map { ArtistEntity(id = "", name = it.name) },
            )
        }
    }

    fun startImport(selectedIds: List<String>) {
        val previous = importJob
        previous?.cancel()
        importJob = viewModelScope.launch(Dispatchers.IO) {
            previous?.join()
            _importProgress.update { null }

            try {
                selectedIds.forEach { id ->
                    val importData = if (id == "liked_songs") {
                        val songs = fetchLikedSongsTracks()
                        PlaylistImportData(
                            title = context.getString(R.string.spotify_liked_songs),
                            songs = songs,
                            localPlaylistId = "SPOTIFY_LIKED_SONGS",
                            thumbnailUrl = null
                        )
                    } else {
                        val playlist = _uiState.value.playlists.firstOrNull { it.id == id }
                        if (playlist != null) {
                            val songs = fetchPlaylistTracks(playlist.id)
                            PlaylistImportData(
                                title = playlist.name,
                                songs = songs,
                                localPlaylistId = "SPOTIFY_PLAYLIST_${playlist.id}",
                                thumbnailUrl = SpotifyMapper.getPlaylistThumbnail(playlist)
                            )
                        } else {
                            null
                        }
                    } ?: return@forEach

                    val total = importData.songs.size
                    val progress = SpotifyImportProgress(
                        playlistName = importData.title,
                        currentSongIndex = 0,
                        totalSongs = total,
                        percent = if (total == 0) 1f else 0f,
                    )
                    _importProgress.value = progress
                    val matches = buildList<SongItem?> {
                        for (batch in importData.songs.chunked(4)) {
                            addAll(coroutineScope {
                                batch.map { song -> async { matchSpotifyTrack(song) } }.awaitAll()
                            })
                            _importProgress.value = progress.copy(
                                currentSongIndex = size,
                                percent = size.toFloat() / total,
                            )
                        }
                    }
                    val matched = matches.filterNotNull()
                    check(matched.size == total) {
                        context.getString(R.string.vivi_spotify_import_incomplete, matched.size, total)
                    }
                    ensureActive()
                    database.withTransaction {
                        val existing = getPlaylist(importData.localPlaylistId)
                        val now = LocalDateTime.now()
                        val entity = existing?.playlist?.copy(
                            name = importData.title,
                            bookmarkedAt = existing.playlist.bookmarkedAt ?: now,
                            lastUpdateTime = now,
                            thumbnailUrl = importData.thumbnailUrl,
                            isEditable = true,
                        ) ?: PlaylistEntity(
                            id = importData.localPlaylistId,
                            name = importData.title,
                            bookmarkedAt = now,
                            lastUpdateTime = now,
                            thumbnailUrl = importData.thumbnailUrl,
                            isEditable = true,
                        )
                        if (existing == null) insert(entity) else update(entity)
                        clearPlaylist(importData.localPlaylistId)
                        matched.forEachIndexed { index, song ->
                            ensureActive()
                            val media = song.toMediaMetadata().copy(inLibrary = now)
                            insert(media)
                            inLibrary(media.id, now)
                            insert(PlaylistSongMap(
                                playlistId = importData.localPlaylistId,
                                songId = media.id,
                                position = index,
                                setVideoId = media.setVideoId,
                            ))
                        }
                    }
                }
                _importProgress.update { old ->
                    old?.copy(isFinished = true) ?: SpotifyImportProgress(
                        playlistName = "",
                        currentSongIndex = 0,
                        totalSongs = 0,
                        percent = 1.0f,
                        isFinished = true
                    )
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                reportException(e)
                _uiState.update { it.copy(errorMessage = e.message ?: "Failed to import playlists") }
            } finally {
                if (_importProgress.value?.isFinished != true) {
                    _importProgress.update { null }
                }
            }
        }
    }

    private suspend fun matchSpotifyTrack(song: Song): SongItem? {
        val artist = song.artists.firstOrNull()?.name.orEmpty()
        val query = if (artist.isEmpty()) song.title else "$artist ${song.title}"
        val artists = song.artists.joinToString(" ") { it.name }
        return YouTube.search(query, filter = YouTube.SearchFilter.FILTER_SONG)
            .getOrThrow().items.filterIsInstance<SongItem>().distinctBy { it.id }
            .maxByOrNull { candidate ->
                SpotifyMapper.matchScore(
                    spotifyTitle = song.title,
                    spotifyArtist = artists,
                    spotifyDurationMs = song.song.duration * 1000,
                    candidateTitle = candidate.title,
                    candidateArtist = candidate.artists.joinToString(" ") { it.name },
                    candidateDurationSec = candidate.duration,
                )
            }
    }

    fun cancelImport() {
        importJob?.cancel()
        _importProgress.update { null }
    }

    fun dismissImportProgress() {
        _importProgress.update { null }
    }

    fun dismissError() {
        _uiState.update { it.copy(errorMessage = null) }
    }
}
