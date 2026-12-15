package org.sunsetware.phocid

import android.app.Application
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import org.sunsetware.phocid.data.Lyrics
import org.sunsetware.phocid.data.PlayerManager
import org.sunsetware.phocid.data.Preferences
import org.sunsetware.phocid.data.UnfilteredTrackIndex
import org.sunsetware.phocid.data.deleteScanCheckpoint
import org.sunsetware.phocid.data.loadScanCheckpoint
import org.sunsetware.phocid.data.saveCbor
import org.sunsetware.phocid.data.scanTracks
import org.sunsetware.phocid.globals.GlobalData
import org.sunsetware.phocid.ui.components.ArtworkCache
import org.sunsetware.phocid.ui.views.library.LibraryScreenTabInfo

class MainViewModel(private val application: Application) : AndroidViewModel(application) {
    private val _initialized = MutableStateFlow(false)
    val initialized = _initialized.asStateFlow()
    private val initializationStarted = AtomicBoolean(false)
    private val scanMutex = Mutex()

    lateinit var playerManager: PlayerManager
    lateinit var uiManager: UiManager

    val preferences
        get() = GlobalData.preferences.asStateFlow()

    val unfilteredTrackIndex
        get() = GlobalData.unfilteredTrackIndex.asStateFlow()

    val libraryIndex
        get() = GlobalData.libraryIndex

    val playlistManager
        get() = GlobalData.playlistManager

    val lyricsCache = AtomicReference(null as Pair<Long, Lyrics>?)
    val carouselArtworkCache = ArtworkCache(viewModelScope, 4)
    val playlistIoDirectory = MutableStateFlow(null as Uri?)
    private val _libraryScanState = MutableStateFlow(null as Boolean?)
    /**
     * - null: not scanning
     * - true: forced (manual)
     * - false: not forced (auto)
     */
    val libraryScanState = _libraryScanState.asStateFlow()
    private val _libraryScanProgress = MutableStateFlow(null as Pair<Int, Int>?)
    val libraryScanProgress = _libraryScanProgress.asStateFlow()

    fun initialize() {
        if (!initializationStarted.getAndSet(true)) {
            viewModelScope.launch {
                while (!GlobalData.initialized.get()) {
                    delay(1)
                }
                playerManager =
                    PlayerManager(GlobalData.playerState, GlobalData.playerTransientState)
                uiManager =
                    UiManager(
                        application.applicationContext,
                        viewModelScope,
                        preferences,
                        libraryIndex,
                        GlobalData.analysisIndex,
                        playlistManager,
                    )
                playerManager.initialize(application.applicationContext)
                _initialized.update { true }
            }
        }
    }

    override fun onCleared() {
        playerManager.close()
        uiManager.close()
        super.onCleared()
    }

    /** Whether an interrupted scan is waiting to be resumed without user input. */
    fun shouldScanLibraryAutomatically(): Boolean {
        return GlobalData.pendingLibraryScan.get()
    }

    /** Whether the library has been indexed before, including installations without the flag. */
    fun hasLibraryBeenScanned(): Boolean {
        val trackIndex = unfilteredTrackIndex.value
        return preferences.value.libraryScanCompleted ||
            trackIndex.version != null ||
            trackIndex.tracks.isNotEmpty()
    }

    @OptIn(ExperimentalSerializationApi::class)
    fun scanLibrary(force: Boolean): Job {
        return viewModelScope.launch {
            withContext(Dispatchers.IO) {
                if (scanMutex.tryLock()) {
                    Log.d("Phocid", "Library scan started")
                    try {
                        _libraryScanProgress.update { null }
                        _libraryScanState.update { force }

                        val context = application.applicationContext
                        val checkpoint = if (force) null else loadScanCheckpoint(context)
                        val resumeTracks = if (checkpoint != null) checkpoint.tracks else emptyMap()
                        val scanForce: Boolean
                        val oldIndex: UnfilteredTrackIndex?
                        when {
                            force -> {
                                scanForce = true
                                oldIndex = null
                            }
                            checkpoint == null -> {
                                scanForce = false
                                oldIndex = unfilteredTrackIndex.value
                            }
                            checkpoint.forced -> {
                                // A forced scan must re-extract everything, so it cannot reuse the
                                // old index for tracks that had not been scanned yet.
                                scanForce = true
                                oldIndex = UnfilteredTrackIndex(null, checkpoint.tracks)
                            }
                            else -> {
                                scanForce = false
                                oldIndex =
                                    unfilteredTrackIndex.value.copy(
                                        tracks =
                                            unfilteredTrackIndex.value.tracks + checkpoint.tracks
                                    )
                            }
                        }
                        GlobalData.pendingLibraryScan.set(true)

                        if (scanForce || preferences.value.alwaysRescanMediaStore) {
                            val mediaScannerSignal = AtomicBoolean(false)
                            // Try to obtain all external storage paths through hack.
                            // Result from getExternalStorageDirectory() is still kept in case the
                            // hack no longer works.
                            val storages =
                                context
                                    .getExternalFilesDirs(null)
                                    .mapNotNull {
                                        it?.parentFile?.parentFile?.parentFile?.parentFile?.path
                                    }
                                    .plus(Environment.getExternalStorageDirectory().path)
                                    .distinct()
                                    .toTypedArray()
                            MediaScannerConnection.scanFile(
                                context,
                                storages,
                                arrayOf("audio/*"),
                            ) { _, _ ->
                                mediaScannerSignal.set(true)
                            }
                            while (!mediaScannerSignal.get()) {
                                delay(1)
                            }
                        }

                        val newTrackIndex =
                            scanTracks(
                                context,
                                preferences.value.advancedMetadataExtraction,
                                preferences.value.disableArtworkColorExtraction,
                                scanForce,
                                resumeTracks,
                                oldIndex,
                                preferences.value.artistMetadataSeparators,
                                preferences.value.artistMetadataSeparatorExceptions,
                                preferences.value.genreMetadataSeparators,
                                preferences.value.genreMetadataSeparatorExceptions,
                            ) { current, total ->
                                _libraryScanProgress.update { current to total }
                            }
                        if (newTrackIndex != null) {
                            // Persist the completed index before dropping the checkpoint, so that
                            // the results survive a process death in between the two operations.
                            if (saveCbor(context, TRACK_INDEX_FILE_NAME, false, newTrackIndex)) {
                                deleteScanCheckpoint(context)
                                GlobalData.pendingLibraryScan.set(false)
                                GlobalData.preferences.update {
                                    it.copy(libraryScanCompleted = true)
                                }
                            }
                            GlobalData.unfilteredTrackIndex.update { newTrackIndex }
                            while (
                                GlobalData.libraryIndex.value.flowVersion <
                                    newTrackIndex.flowVersion
                            ) {
                                delay(1)
                            }
                            GlobalData.analysisManager.requestAnalyze()
                            Log.d("Phocid", "Library scan completed")
                        } else {
                            Log.d("Phocid", "Library scan aborted: permission denied")
                            if (loadScanCheckpoint(context) == null) {
                                GlobalData.pendingLibraryScan.set(false)
                            }
                        }
                        playlistManager.syncPlaylists()
                    } finally {
                        scanMutex.unlock()
                        _libraryScanState.update { null }
                    }
                } else {
                    while (scanMutex.isLocked) {
                        delay(1)
                    }
                }
            }
        }
    }

    fun updatePreferences(transform: (Preferences) -> Preferences) {
        GlobalData.preferences.update(transform)
    }

    fun updateTabInfo(index: Int, transform: (LibraryScreenTabInfo) -> LibraryScreenTabInfo) {
        GlobalData.preferences.update { preferences ->
            val type = preferences.tabs[index].type
            preferences.copy(
                tabSettings =
                    preferences.tabSettings.mapValues {
                        if (it.key == type) transform(it.value) else it.value
                    }
            )
        }
    }
}
