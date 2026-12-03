package com.nsl.downloader.service

import android.content.Context
import android.net.Uri
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CancellationException

/**
 * Remuxes a video-only track and an audio-only track into one MP4.
 *
 * YouTube serves everything above 360p as separate DASH renditions, so the
 * high-quality path has to recombine them. This is a pure container operation —
 * samples are copied, never re-encoded — which is why [YouTubeResolver] only
 * offers AVC-in-MP4 video and AAC/M4A audio: those are the codecs `MediaMuxer`
 * accepts in an MP4.
 *
 * @see com.nsl.downloader.youtube.YouTubeResolver
 */
object Mp4Muxer {

    private const val DEFAULT_BUFFER_BYTES = 1 shl 20

    fun mux(
        videoFile: File,
        audioFile: File,
        output: File,
        onProgress: (Int) -> Unit = {},
        checkCancelled: () -> Unit = {}
    ): Boolean = muxSources(
        { it.setDataSource(videoFile.absolutePath) },
        { it.setDataSource(audioFile.absolutePath) }, output, onProgress, checkCancelled)

    fun repair(context: Context, source: Uri, output: File,
        onProgress: (Int) -> Unit = {}, checkCancelled: () -> Unit = {}): Boolean = muxSources(
        { it.setDataSource(context, source, null) }, null, output, onProgress, checkCancelled)

    /**
     * Rewrites one already-downloaded file (typically a concatenated transport
     * stream) into an MP4 without re-encoding, stripping the ADTS headers that
     * make an MP4 audio track unplayable.
     *
     * This is what [repair] does after the fact; running it while the download
     * is still in hand is what keeps a finished movie playable straight away.
     * A source with no audio track is remuxed video-only rather than refused —
     * there is nothing to strip, but the container still has to become MP4.
     */
    fun remux(input: File, output: File,
        onProgress: (Int) -> Unit = {}, checkCancelled: () -> Unit = {}): Boolean = muxSources(
        { it.setDataSource(input.absolutePath) }, null, output, onProgress, checkCancelled,
        requireAudio = false)

    fun needsAudioRepair(context: Context, source: Uri): Boolean {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, source, null)
            val track = selectTrack(extractor, "audio/") ?: return false
            val format = extractor.getTrackFormat(track)
            if (format.getString(MediaFormat.KEY_MIME) != "audio/mp4a-latm") return false
            val buffer = ByteBuffer.allocate(maxOf(maxInputSize(format), DEFAULT_BUFFER_BYTES))
            val size = extractor.readSampleData(buffer, 0)
            size > 0 && AdtsSamples.split(buffer, size) != null
        } finally { extractor.release() }
    }

    private fun muxSources(
        setVideoSource: (MediaExtractor) -> Unit,
        setAudioSource: ((MediaExtractor) -> Unit)?,
        output: File, onProgress: (Int) -> Unit, checkCancelled: () -> Unit,
        requireAudio: Boolean = true
    ): Boolean {
        var muxer: MediaMuxer? = null
        val videoExtractor = MediaExtractor()
        val audioExtractor = if (setAudioSource == null) videoExtractor else MediaExtractor()
        var complete = false

        try {
            setVideoSource(videoExtractor)
            setAudioSource?.invoke(audioExtractor)

            val videoTrack = selectTrack(videoExtractor, "video/") ?: return false
            val audioTrack = selectTrack(audioExtractor, "audio/")
            if (audioTrack == null && requireAudio) return false
            val videoFormat = videoExtractor.getTrackFormat(videoTrack)
            val audioFormat = audioTrack?.let { audioExtractor.getTrackFormat(it) }
            // TS extractors can return several ADTS frames in one sample. The
            // MP4 track must contain individual AAC access units without ADTS.
            audioFormat?.setInteger(MediaFormat.KEY_IS_ADTS, 0)

            muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val outVideo = muxer.addTrack(videoFormat)
            val outAudio = audioFormat?.let { muxer.addTrack(it) }
            muxer.start()

            val bufferSize = maxOf(
                maxInputSize(videoFormat), audioFormat?.let { maxInputSize(it) } ?: 0,
                DEFAULT_BUFFER_BYTES
            )
            val buffer = ByteBuffer.allocate(bufferSize)
            val video = Track(outVideo, videoFormat)
            val audio = if (outAudio != null && audioFormat != null) Track(outAudio, audioFormat) else null
            if (audioExtractor === videoExtractor) {
                // Drain both tracks as they arrive. Scanning a long TS once per track
                // can exhaust the platform extractor while it queues the unread track.
                val tracks = mutableMapOf(videoTrack to video)
                if (audioTrack != null && audio != null) tracks[audioTrack] = audio
                copyTracks(videoExtractor, tracks, muxer, buffer, 0, 100, onProgress, checkCancelled)
            } else {
                copyTracks(videoExtractor, mapOf(videoTrack to video), muxer, buffer, 0, 70,
                    onProgress, checkCancelled)
                if (audioTrack != null && audio != null) {
                    copyTracks(audioExtractor, mapOf(audioTrack to audio), muxer, buffer, 70, 100,
                        onProgress, checkCancelled)
                }
            }
            checkCancelled()
            // stop() writes the MP4 sample tables. A failure here must not be
            // reported as a completed download with an unplayable container.
            muxer.stop()
            complete = output.length() > 0
            return complete
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return false
        } finally {
            runCatching { muxer?.release() }
            runCatching { videoExtractor.release() }
            if (audioExtractor !== videoExtractor) runCatching { audioExtractor.release() }
            if (!complete) output.delete()
        }
    }

    private fun selectTrack(extractor: MediaExtractor, prefix: String): Int? {
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith(prefix)) {
                extractor.selectTrack(i)
                return i
            }
        }
        return null
    }

    private fun maxInputSize(format: MediaFormat): Int =
        runCatching { format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) }.getOrDefault(0)

    private class Track(val outputIndex: Int, format: MediaFormat) {
        val isAac = format.getString(MediaFormat.KEY_MIME) == "audio/mp4a-latm"
        val durationUs = runCatching { format.getLong(MediaFormat.KEY_DURATION) }.getOrDefault(0L)
    }

    private fun copyTracks(
        extractor: MediaExtractor,
        tracks: Map<Int, Track>,
        muxer: MediaMuxer,
        buffer: ByteBuffer,
        progressFrom: Int,
        progressTo: Int,
        onProgress: (Int) -> Unit,
        checkCancelled: () -> Unit
    ) {
        val info = MediaCodec.BufferInfo()
        val durationUs = tracks.values.maxOf { it.durationUs }
        var lastProgress = -1
        fun report(sampleTimeUs: Long, complete: Boolean = false) {
            val progress = if (complete || durationUs <= 0L) {
                if (complete) progressTo else progressFrom
            } else {
                progressFrom + (
                    sampleTimeUs.coerceIn(0L, durationUs) *
                        (progressTo - progressFrom) / durationUs
                    ).toInt()
            }
            if (progress > lastProgress) {
                lastProgress = progress
                onProgress(progress)
            }
        }

        report(0L)
        while (true) {
            checkCancelled()
            buffer.clear()
            val size = extractor.readSampleData(buffer, 0)
            if (size < 0) break
            val track = tracks.getValue(extractor.sampleTrackIndex)
            val aacFrames = if (track.isAac) {
                AdtsSamples.split(buffer, size)
            } else null
            if (aacFrames != null) {
                for (frame in aacFrames) {
                    info.offset = frame.offset
                    info.size = frame.size
                    info.presentationTimeUs = extractor.sampleTime + frame.timeOffsetUs
                    info.flags = MediaCodec.BUFFER_FLAG_KEY_FRAME
                    muxer.writeSampleData(track.outputIndex, buffer, info)
                }
            } else {
                info.offset = 0
                info.size = size
                info.presentationTimeUs = extractor.sampleTime
                info.flags = sampleFlagsToBufferFlags(extractor.sampleFlags)
                muxer.writeSampleData(track.outputIndex, buffer, info)
            }
            report(info.presentationTimeUs)
            // Some device extractors keep exposing the final sample after
            // advance() returns false. Respecting its result prevents an
            // endless final-sample write that leaves the UI parked at 92%.
            if (!extractor.advance()) break
        }
        checkCancelled()
        report(durationUs, complete = true)
    }

    /** `MediaExtractor.SAMPLE_FLAG_*` and `MediaCodec.BUFFER_FLAG_*` differ. */
    private fun sampleFlagsToBufferFlags(sampleFlags: Int): Int =
        if (sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
            MediaCodec.BUFFER_FLAG_KEY_FRAME
        } else {
            0
        }
}
