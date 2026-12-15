@file:OptIn(ExperimentalSerializationApi::class)

package org.sunsetware.phocid.data

import android.content.Context
import android.util.Log
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.encodeToByteArray
import org.sunsetware.phocid.TRACK_SCAN_CHECKPOINT_FILE_NAME

/**
 * State of an unfinished library scan, persisted so that the process being killed does not throw
 * away all the metadata extraction work that has already been done.
 *
 * [tracks] only contains tracks that were scanned in the interrupted run. The previously saved
 * index still holds everything else. [forced] records whether the interrupted scan was a full
 * rescan, which must not reuse metadata from the old index.
 */
@Serializable
data class ScanCheckpoint(val forced: Boolean = false, val tracks: Map<Long, Track> = emptyMap()) {
    fun upgrade(): ScanCheckpoint {
        return copy(tracks = tracks.mapValues { it.value.upgrade() })
    }
}

private const val CHECKPOINT_MAGIC = 0x5048434B
private const val CHECKPOINT_VERSION = 1
private const val CHECKPOINT_MAX_RECORD_SIZE = 16 * 1024 * 1024

private val checkpointCbor = Cbor { ignoreUnknownKeys = true }

private fun checkpointFile(context: Context) =
    File(context.filesDir, TRACK_SCAN_CHECKPOINT_FILE_NAME)

private fun checkpointTempFile(context: Context) =
    File(context.filesDir, "$TRACK_SCAN_CHECKPOINT_FILE_NAME.tmp")

/**
 * Reads a checkpoint journal. Records are appended individually, so a process death can only leave
 * a truncated last record behind; everything before it is still recovered.
 */
fun loadScanCheckpoint(context: Context): ScanCheckpoint? {
    val file = checkpointFile(context)
    if (!file.exists()) return null
    return try {
        BufferedInputStream(file.inputStream()).use { buffered ->
            DataInputStream(buffered).use { input ->
                if (input.readInt() != CHECKPOINT_MAGIC) return null
                if (input.readInt() != CHECKPOINT_VERSION) return null
                val forced = input.readBoolean()
                val tracks = HashMap<Long, Track>()
                while (true) {
                    val size =
                        try {
                            input.readInt()
                        } catch (_: EOFException) {
                            break
                        }
                    if (size <= 0 || size > CHECKPOINT_MAX_RECORD_SIZE) break
                    val bytes = ByteArray(size)
                    try {
                        input.readFully(bytes)
                    } catch (_: EOFException) {
                        break
                    }
                    val track =
                        try {
                            checkpointCbor.decodeFromByteArray(Track.serializer(), bytes)
                        } catch (ex: Exception) {
                            Log.e("Phocid", "Can't read library scan checkpoint record", ex)
                            break
                        }
                    tracks[track.id] = track.upgrade()
                }
                ScanCheckpoint(forced, tracks)
            }
        }
    } catch (ex: Exception) {
        Log.e("Phocid", "Can't load library scan checkpoint", ex)
        null
    }
}

/**
 * Append-only writer for a checkpoint journal. The initial contents (tracks recovered from a
 * previous run) are written to a temporary file which is then moved into place, so an interruption
 * while starting the scan cannot destroy the previous checkpoint.
 */
class ScanCheckpointWriter private constructor(private val output: DataOutputStream) :
    AutoCloseable {
    private var closed = false

    @Synchronized
    fun append(tracks: Collection<Track>) {
        if (closed || tracks.isEmpty()) return
        try {
            for (track in tracks) {
                val bytes = checkpointCbor.encodeToByteArray(Track.serializer(), track)
                output.writeInt(bytes.size)
                output.write(bytes)
            }
            output.flush()
        } catch (ex: Exception) {
            Log.e("Phocid", "Can't write library scan checkpoint", ex)
            runCatching { close() }
        }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        runCatching { output.close() }
    }

    companion object {
        fun create(
            context: Context,
            forced: Boolean,
            initialTracks: Collection<Track>,
        ): ScanCheckpointWriter? {
            val file = checkpointFile(context)
            val tempFile = checkpointTempFile(context)
            return try {
                DataOutputStream(BufferedOutputStream(tempFile.outputStream())).use { output ->
                    output.writeInt(CHECKPOINT_MAGIC)
                    output.writeInt(CHECKPOINT_VERSION)
                    output.writeBoolean(forced)
                    for (track in initialTracks) {
                        val bytes = checkpointCbor.encodeToByteArray(Track.serializer(), track)
                        output.writeInt(bytes.size)
                        output.write(bytes)
                    }
                    output.flush()
                }
                try {
                    Files.move(
                        tempFile.toPath(),
                        file.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE,
                    )
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(
                        tempFile.toPath(),
                        file.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                }
                ScanCheckpointWriter(
                    DataOutputStream(BufferedOutputStream(FileOutputStream(file, true)))
                )
            } catch (ex: Exception) {
                Log.e("Phocid", "Can't create library scan checkpoint", ex)
                tempFile.delete()
                null
            }
        }
    }
}

fun deleteScanCheckpoint(context: Context) {
    checkpointFile(context).delete()
    checkpointTempFile(context).delete()
    // Clean up the backup naming used by the regular CBOR save manager.
    File(context.filesDir, "$TRACK_SCAN_CHECKPOINT_FILE_NAME.bak").delete()
}
