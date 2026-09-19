package org.sunsetware.phocid.data

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.util.Log

data class MonoAudioSamples(val samples: FloatArray, val sampleRate: Int)

/**
 * Decodes audio [Uri]s to mono float samples using [MediaExtractor] + [MediaCodec] — i.e. the
 * platform decoders that understand OPUS/OGG/etc. that Symphonia on the native side can't handle.
 *
 * A single instance owns one extractor and one codec and [decode]s tracks sequentially, so a worker
 * coroutine should keep one instance alive for its lifetime. Spinning up a fresh extractor + codec
 * per track (from multiple threads at once) wedges the platform media services, so don't do that.
 *
 * Decoded length is capped at [capSeconds] so a track can't balloon into gigabytes of floats.
 */
class AudioSamplesDecoder(private val context: Context) : AutoCloseable {
    private val extractor = MediaExtractor()
    private var codec: MediaCodec? = null
    private var codecMime: String? = null
    private val codecInfo = MediaCodec.BufferInfo()

    fun decode(uri: Uri, capSeconds: Int = 90): MonoAudioSamples? {
        var audioFormat: MediaFormat? = null
        try {
            extractor.setDataSource(context, uri, null)
            audioFormat = selectAudioTrack()
        } catch (ex: Exception) {
            Log.w("Phocid", "Can't open $uri", ex)
            return null
        }
        val format = audioFormat
            ?: run {
                Log.w("Phocid", "No audio track in $uri")
                return null
            }
        val mime = format.getString(MediaFormat.KEY_MIME)
            ?: run {
                Log.w("Phocid", "No mime for $uri")
                return null
            }
        return try {
            if (codecMime != mime) {
                runCatching { codec?.stop() }
                runCatching { codec?.release() }
                codec = MediaCodec.createDecoderByType(mime).also {
                    it.configure(format, null, null, 0)
                    it.start()
                    codecMime = mime
                }
            } else {
                val codec = codec!!
                runCatching { codec.stop() }
                codec.configure(format, null, null, 0)
                codec.start()
            }
            decodeLoop(capSeconds)
        } catch (ex: Exception) {
            Log.e("Phocid", "MediaCodec failed for $uri", ex)
            null
        }
    }

    private fun selectAudioTrack(): MediaFormat? {
        for (i in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(i)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("audio/")) {
                extractor.selectTrack(i)
                return format
            }
        }
        return null
    }

    private fun decodeLoop(capSeconds: Int): MonoAudioSamples? {
        val codec = codec!!
        val parts = ArrayList<FloatArray>()
        var totalFrames = 0
        var sampleRate = 0
        var channelCount = 2
        var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT
        var formatKnown = false

        var inputEos = false
        var outputEos = false
        var iterSinceOutput = 0
        val startNs = System.nanoTime()

        while (!outputEos) {
            if (sampleRate > 0 && totalFrames >= sampleRate * capSeconds) {
                inputEos = true
            }
            if (System.nanoTime() - startNs > 120_000_000_000L) {
                // Safety valve: give up on a pathological track instead of hanging a worker forever.
                Log.w("Phocid", "decode timed out after 120s")
                break
            }
            if (!inputEos) {
                val index = codec.dequeueInputBuffer(5_000L)
                if (index >= 0) {
                    val sampleSize = extractor.sampleSize
                    if (sampleSize < 0) {
                        inputEos = true
                        codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    } else {
                        val input = codec.getInputBuffer(index)!!
                        val size = extractor.readSampleData(input, 0)
                        codec.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }
            when (val outIndex = codec.dequeueOutputBuffer(codecInfo, 5_000L)) {
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val outputFormat = codec.outputFormat
                    sampleRate = outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    channelCount = outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    pcmEncoding =
                        outputFormat.getInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                    formatKnown = true
                }
                MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    iterSinceOutput += 1
                    if (iterSinceOutput > 40 && !formatKnown) {
                        // Some formats only produce output after the first input chunk; allow that.
                        iterSinceOutput = 0
                    }
                }
                else ->
                    if (outIndex >= 0) {
                        iterSinceOutput = 0
                        val output = codec.getOutputBuffer(outIndex)!!
                        val size = codecInfo.size
                        if (size > 0 && formatKnown) {
                            val chunk = ByteArray(size)
                            output.position(codecInfo.offset)
                            output.get(chunk)
                            val mono = convertToMonoFrames(chunk, channelCount, pcmEncoding)
                            if (mono != null) {
                                parts += mono
                                totalFrames += mono.size
                            }
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                        if ((codecInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputEos = true
                        }
                    }
            }
        }
        if (parts.isEmpty()) return null
        val combined = FloatArray(totalFrames)
        var pos = 0
        for (part in parts) {
            System.arraycopy(part, 0, combined, pos, part.size)
            pos += part.size
        }
        return MonoAudioSamples(combined, sampleRate)
    }

    private fun convertToMonoFrames(
        chunk: ByteArray,
        channelCount: Int,
        pcmEncoding: Int,
    ): FloatArray? {
        return when (pcmEncoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val frames = chunk.size / (channelCount * 4)
                val mono = FloatArray(frames)
                var p = 0
                for (f in 0 until frames) {
                    var sum = 0f
                    for (c in 0 until channelCount) {
                        val bits =
                            (chunk[p].toInt() and 0xff) or
                                ((chunk[p + 1].toInt() and 0xff) shl 8) or
                                ((chunk[p + 2].toInt() and 0xff) shl 16) or
                                ((chunk[p + 3].toInt() and 0xff) shl 24)
                        sum += Float.fromBits(bits)
                        p += 4
                    }
                    mono[f] = sum / channelCount
                }
                mono
            }
            AudioFormat.ENCODING_PCM_8BIT -> {
                val frames = chunk.size / channelCount
                val mono = FloatArray(frames)
                var p = 0
                for (f in 0 until frames) {
                    var sum = 0f
                    for (c in 0 until channelCount) {
                        sum += (chunk[p].toInt() and 0xff) / 128f - 1f
                        p += 1
                    }
                    mono[f] = sum / channelCount
                }
                mono
            }
            else -> {
                // 16-bit PCM: what every platform audio decoder emits.
                val frames = chunk.size / (channelCount * 2)
                val mono = FloatArray(frames)
                var p = 0
                for (f in 0 until frames) {
                    var sum = 0f
                    for (c in 0 until channelCount) {
                        val lo = chunk[p].toInt() and 0xff
                        val hi = chunk[p + 1].toInt() and 0xff
                        sum += (hi shl 8 or lo).toShort() / 32768f
                        p += 2
                    }
                    mono[f] = sum / channelCount
                }
                mono
            }
        }
    }

    override fun close() {
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        codecMime = null
        runCatching { extractor.release() }
    }
}