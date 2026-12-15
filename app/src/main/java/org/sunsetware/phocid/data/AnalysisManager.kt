package org.sunsetware.phocid.data

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.sunsetware.phocid.ANALYSIS_PROGRESS_CHANNEL_ID
import org.sunsetware.phocid.ANALYSIS_PROGRESS_NOTIFICATION_ID
import org.sunsetware.phocid.NOTIFICATION_PERMISSION
import org.sunsetware.phocid.R
import org.sunsetware.phocid.globals.GlobalData
import org.sunsetware.phocid.utils.icuFormat

private const val ANALYSIS_BATCH_SIZE = 32
private const val ANALYSIS_PROGRESS_UPDATE_INTERVAL = 4

class AnalysisManager(context: Context, private val coroutineScope: CoroutineScope) :
    AutoCloseable {
    private val context: Context = context.applicationContext
    private val notificationManager = context.getSystemService(NotificationManager::class.java)

    init {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel =
                NotificationChannel(
                        ANALYSIS_PROGRESS_CHANNEL_ID,
                        context.getString(R.string.analysis_progress_channel_name),
                        NotificationManager.IMPORTANCE_LOW,
                    )
                    .apply { setShowBadge(false) }
            notificationManager.createNotificationChannel(channel)
        }
    }

    private val mutex = Mutex()
    private var collectorJob: Job? = null
    private var notificationJob: Job? = null
    private var analysisJob: Job? = null
    private val _progress = MutableStateFlow(null as Pair<Int, Int>?)
    val progress: StateFlow<Pair<Int, Int>?> = _progress.asStateFlow()

    fun initialize() {
        collectorJob =
            coroutineScope.launch {
                combine(GlobalData.unfilteredTrackIndex, GlobalData.preferences) { _, preferences ->
                        preferences.dailyMixEnabled
                    }
                    .onEach { enabled -> if (enabled) requestAnalyze() else cancelAnalysis() }
                    .collect()
            }
        notificationJob =
            coroutineScope.launch { _progress.collect { updateProgressNotification(it) } }
    }

    private fun notificationsEnabled(): Boolean =
        NOTIFICATION_PERMISSION == null ||
            ContextCompat.checkSelfPermission(context, NOTIFICATION_PERMISSION) ==
                PackageManager.PERMISSION_GRANTED

    private fun updateProgressNotification(progress: Pair<Int, Int>?) {
        if (!notificationsEnabled()) return
        if (progress == null) {
            notificationManager.cancel(ANALYSIS_PROGRESS_NOTIFICATION_ID)
            return
        }
        notificationManager.notify(
            ANALYSIS_PROGRESS_NOTIFICATION_ID,
            NotificationCompat.Builder(context, ANALYSIS_PROGRESS_CHANNEL_ID)
                .setSmallIcon(R.drawable.notification_icon)
                .setContentTitle(context.getString(R.string.analysis_progress_title))
                .setContentText(
                    context
                        .getString(R.string.analysis_progress_text)
                        .icuFormat(progress.first, progress.second)
                )
                .setProgress(progress.second, progress.first, false)
                .setOnlyAlertOnce(true)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build(),
        )
    }

    /** Explicitly kick off an analysis pass, e.g. right after [scanLibrary] completes. */
    fun requestAnalyze() {
        if (!GlobalData.preferences.value.dailyMixEnabled) {
            cancelAnalysis()
            return
        }
        coroutineScope.launch { analyze() }
    }

    /** Stop the current analysis pass, e.g. when the Daily mix feature is disabled. */
    fun cancelAnalysis() {
        analysisJob?.cancel()
        analysisJob = null
        _progress.update { null }
    }

    private suspend fun analyze() {
        if (!GlobalData.preferences.value.dailyMixEnabled) return
        if (analysisJob?.isActive == true) return
        mutex.withLock {
            if (!GlobalData.preferences.value.dailyMixEnabled) return
            if (analysisJob?.isActive == true) return
            analysisJob = coroutineScope.launch { analyzeWorker() }
        }
    }

    private suspend fun analyzeWorker() {
        try {
            withContext(Dispatchers.Default.limitedParallelism(2)) {
                while (currentCoroutineContext().isActive) {
                    if (!GlobalData.preferences.value.dailyMixEnabled) break

                    val trackIndex = GlobalData.unfilteredTrackIndex.value
                    val known = GlobalData.analysisIndex.value.entries
                    val pending =
                        trackIndex.tracks.values.filter {
                            val entry = known[it.id]
                            entry == null ||
                                entry.version != it.version ||
                                (entry.features == null && !entry.failed)
                        }
                    if (pending.isEmpty()) break

                    val processed = AtomicInteger(0)
                    _progress.update { 0 to pending.size }
                    val mimeByTrack = queryTrackInfo()
                    val cacheDir = File(context.cacheDir, "analysis").apply { mkdirs() }
                    val pendingResults = HashMap<Long, AnalysisEntry>()

                    fun flushResults() {
                        if (pendingResults.isEmpty()) return
                        val entries = HashMap(pendingResults)
                        GlobalData.analysisIndex.update { index ->
                            index.copy(entries = index.entries + entries)
                        }
                        pendingResults.clear()
                    }

                    try {
                        coroutineScope {
                            val channel = Channel<Track>(Channel.UNLIMITED)
                            val producer = launch {
                                pending.forEach { channel.send(it) }
                                channel.close()
                            }
                            val worker = launch {
                                for (track in channel) {
                                    if (!isActive) break
                                    if (!GlobalData.preferences.value.dailyMixEnabled) break
                                    yield()
                                    val trackInfo = mimeByTrack[track.id] ?: Triple("", "", "")
                                    val start = System.nanoTime()
                                    val (result, error) =
                                        withTimeout(120_000L) {
                                            withContext(Dispatchers.IO) {
                                                var resolved: Resolved? = null
                                                try {
                                                    resolved =
                                                        resolveFile(
                                                            track.id,
                                                            trackInfo.first,
                                                            trackInfo.second,
                                                            trackInfo.third,
                                                            cacheDir,
                                                        )
                                                } catch (ex: Exception) {
                                                    return@withContext (null to ex.message)
                                                }
                                                if (resolved == null)
                                                    return@withContext (null to "no file")
                                                try {
                                                    val isOpus = sniffOpus(resolved.file)
                                                    val features =
                                                        BlissNative.analyzeAudioFileOrNull(
                                                            resolved.file.absolutePath,
                                                            isOpus,
                                                        )
                                                    features?.toList() to null
                                                } catch (ex: Exception) {
                                                    null to ex.message
                                                } finally {
                                                    if (resolved.owned) resolved.file.delete()
                                                }
                                            }
                                        }
                                    val features = result
                                    val decodeMs = (System.nanoTime() - start) / 1_000_000
                                    val failed = features == null
                                    pendingResults[track.id] =
                                        AnalysisEntry(
                                            track.id,
                                            track.version,
                                            features,
                                            failed = failed,
                                        )
                                    if (pendingResults.size >= ANALYSIS_BATCH_SIZE) {
                                        flushResults()
                                    }
                                    val totalMs = (System.nanoTime() - start) / 1_000_000
                                    Log.d(
                                        "Phocid",
                                        "track ${track.id} total=${totalMs} copy=${decodeMs} result=${features?.size ?: "null"}${if (failed) " err=${error ?: "null"}" else ""}",
                                    )
                                    val count = processed.incrementAndGet()
                                    if (
                                        count % ANALYSIS_PROGRESS_UPDATE_INTERVAL == 0 ||
                                            count == pending.size
                                    ) {
                                        _progress.update { count to (it?.second ?: pending.size) }
                                    }
                                }
                            }
                            worker.join()
                            producer.join()
                        }
                    } finally {
                        flushResults()
                    }
                }
            }
        } finally {
            _progress.update { null }
        }
    }

    private fun queryTrackInfo(): Map<Long, Triple<String, String, String>> {
        val map = mutableMapOf<Long, Triple<String, String, String>>()
        try {
            context.contentResolver
                .query(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    arrayOf(
                        MediaStore.Audio.Media._ID,
                        MediaStore.Audio.Media.MIME_TYPE,
                        MediaStore.Audio.Media.DISPLAY_NAME,
                        MediaStore.Audio.Media.DATA,
                    ),
                    null,
                    null,
                    null,
                )
                ?.use { c ->
                    val idCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                    val mimeCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.MIME_TYPE)
                    val nameCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                    val dataCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DATA)
                    while (c.moveToNext()) {
                        map[c.getLong(idCol)] =
                            Triple(
                                c.getString(mimeCol).orEmpty(),
                                c.getString(nameCol).orEmpty(),
                                c.getString(dataCol).orEmpty(),
                            )
                    }
                }
        } catch (ex: Exception) {
            Log.w("Phocid", "track info query failed", ex)
        }
        return map
    }

    private data class Resolved(val file: File, val owned: Boolean)

    private fun resolveFile(
        trackId: Long,
        mime: String,
        displayName: String,
        dataPath: String,
        cacheDir: File,
    ): Resolved? {
        if (dataPath.isNotBlank()) {
            val direct = File(dataPath)
            if (direct.isFile && direct.length() > 0) {
                return Resolved(direct, owned = false)
            }
        }
        val nameExt =
            displayName.substringAfterLast('.', "").lowercase().take(6).filter {
                it.isLetterOrDigit()
            }
        val ext =
            nameExt.ifEmpty {
                when {
                    mime.contains("flac") -> "flac"
                    mime.contains("aac") || mime.contains("mp4") || mime.contains("m4a") -> "m4a"
                    mime.contains("mpeg") -> "mp3"
                    mime.contains("ogg") || mime.contains("vorbis") -> "ogg"
                    mime.contains("wav") -> "wav"
                    else -> "bin"
                }
            }
        val out = File(cacheDir, "$trackId.$ext")
        try {
            val src =
                ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, trackId)
            context.contentResolver.openInputStream(src)?.use { inp ->
                out.outputStream().use { outp -> inp.copyTo(outp) }
            } ?: return null
            return Resolved(out, owned = true)
        } catch (ex: Exception) {
            out.delete()
            throw ex
        }
    }

    private fun sniffOpus(file: File): Boolean {
        return try {
            file.inputStream().use { inp ->
                val buf = ByteArray(128)
                val n = inp.read(buf)
                String(buf, 0, n.coerceAtLeast(0)).contains("OpusHead")
            }
        } catch (ex: Exception) {
            false
        }
    }

    override fun close() {
        analysisJob?.cancel()
        collectorJob?.cancel()
        notificationJob?.cancel()
        notificationManager.cancel(ANALYSIS_PROGRESS_NOTIFICATION_ID)
    }
}
