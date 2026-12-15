package org.sunsetware.phocid

import java.io.File
import kotlin.time.Duration.Companion.seconds
import org.assertj.core.api.Assertions.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.sunsetware.phocid.data.ScanCheckpointWriter
import org.sunsetware.phocid.data.Track
import org.sunsetware.phocid.data.deleteScanCheckpoint
import org.sunsetware.phocid.data.loadScanCheckpoint

@RunWith(RobolectricTestRunner::class)
class ScanCheckpointTest {
    private val context
        get() = RuntimeEnvironment.getApplication()

    @Before
    @After
    fun clearCheckpoint() {
        deleteScanCheckpoint(context)
    }

    @Test
    fun checkpoint_roundTripAndAppend() {
        val writer = requireNotNull(ScanCheckpointWriter.create(context, true, listOf(track(1))))
        writer.append(listOf(track(2)))
        writer.close()

        val checkpoint = requireNotNull(loadScanCheckpoint(context))
        assertThat(checkpoint.forced).isTrue()
        assertThat(checkpoint.tracks.keys).containsExactlyInAnyOrder(1L, 2L)
    }

    @Test
    fun checkpoint_truncatedRecordRecoversEarlierTracks() {
        val writer = requireNotNull(ScanCheckpointWriter.create(context, false, listOf(track(1))))
        writer.append(listOf(track(2)))
        writer.close()

        // Simulate the process dying while a record is being appended.
        File(context.filesDir, TRACK_SCAN_CHECKPOINT_FILE_NAME)
            .appendBytes(byteArrayOf(0, 0, 0, 16, 1, 2))

        val checkpoint = requireNotNull(loadScanCheckpoint(context))
        assertThat(checkpoint.forced).isFalse()
        assertThat(checkpoint.tracks.keys).containsExactlyInAnyOrder(1L, 2L)
    }

    private fun track(id: Long): Track {
        return Track(
            id = id,
            path = "/music/$id.mp3",
            fileName = "$id.mp3",
            dateAdded = 0,
            version = 1,
            title = "Track $id",
            artists = listOf("Artist"),
            album = "Album",
            albumArtists = listOf("Artist"),
            genres = listOf("Genre"),
            year = 2020,
            originalYear = null,
            trackNumber = id.toInt(),
            discNumber = 1,
            duration = 1.seconds,
            size = 1,
            format = "mp3",
            sampleRate = 44100,
            bitRate = 320,
            bitDepth = 16,
            hasArtwork = false,
            vibrantColor = null,
            mutedColor = null,
            unsyncedLyrics = null,
            comment = null,
        )
    }
}
