package screen.req.you

import android.content.ContentValues
import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.projection.MediaProjection
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import android.view.Surface
import java.io.IOException
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * Records the screen (H.264) and the device's INTERNAL audio (AAC, via
 * AudioPlaybackCapture) into an MP4 saved in Movies/ScreenRec.
 * The microphone is never used.
 */
class ScreenRecorder(
    private val context: Context,
    private val projection: MediaProjection,
    private val cfg: RecordConfig,
    private val onMessage: (String) -> Unit
) {
    private companion object {
        const val TAG = "ScreenRecorder"
        const val SAMPLE_RATE = 44100
        const val CHANNELS = 2
        const val BYTES_PER_FRAME = 4 // 16-bit stereo
        const val CHUNK_BYTES = 4096
    }

    private class Pending(val video: Boolean, val data: ByteBuffer, val info: MediaCodec.BufferInfo)

    private var videoEncoder: MediaCodec? = null
    private var audioEncoder: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var inputSurface: Surface? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var muxer: MediaMuxer? = null
    private var pfd: ParcelFileDescriptor? = null
    private var outputUri: Uri? = null

    private var videoThread: Thread? = null
    private var audioThread: Thread? = null

    @Volatile private var running = false
    @Volatile private var paused = false
    @Volatile private var pausedTotalUs = 0L
    @Volatile private var waitKeyFrame = false
    private var pauseStartUs = 0L
    private var startUs = 0L

    private val muxerLock = Any()
    private var videoTrack = -1
    private var audioTrack = -1
    private var audioExpected = false
    private var muxerStarted = false
    private var sampleWritten = false
    private val pending = ArrayList<Pending>()
    private var lastAudioOutPts = -1L

    private fun nowUs() = System.nanoTime() / 1000

    fun elapsedMs(): Long {
        if (!running) return 0L
        val ref = if (paused) pauseStartUs else nowUs()
        return max(0L, (ref - startUs - pausedTotalUs) / 1000)
    }

    @Throws(Exception::class)
    fun start() {
        val name = "ScreenRec_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "$name.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/ScreenRec")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Cannot create output file")
        outputUri = uri

        try {
            pfd = context.contentResolver.openFileDescriptor(uri, "w")
                ?: throw IOException("Cannot open output file")
            muxer = MediaMuxer(pfd!!.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            setupVideo()
            setupAudio()

            running = true
            startUs = nowUs()

            virtualDisplay = projection.createVirtualDisplay(
                "ScreenRec", cfg.width, cfg.height, cfg.dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                inputSurface, null, null
            )

            videoThread = Thread({ videoLoop() }, "rec-video").also { it.start() }
            if (audioRecord != null) {
                audioThread = Thread({ audioLoop() }, "rec-audio").also { it.start() }
            }
        } catch (e: Exception) {
            running = false
            releaseAll()
            try { context.contentResolver.delete(uri, null, null) } catch (_: Exception) {}
            throw e
        }
    }

    private fun setupVideo() {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, cfg.width, cfg.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, cfg.bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, cfg.fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            // Keeps the video timeline alive when the screen is static.
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
        }
        val enc = MediaCodec.createByCodecName(cfg.codecName)
        videoEncoder = enc
        enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        inputSurface = enc.createInputSurface()
        enc.start()
    }

    /** Internal audio only. On any failure we record video without sound; we never fall back to the mic. */
    private fun setupAudio() {
        if (!cfg.internalAudio) return
        try {
            val capture = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val audioFormat = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT
            )
            @Suppress("MissingPermission")
            val rec = AudioRecord.Builder()
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(max(minBuf * 2, 32768))
                .setAudioPlaybackCaptureConfig(capture)
                .build()
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                onMessage(Msg.AUDIO_UNSUPPORTED)
                return
            }

            val aFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, CHANNELS).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            enc.configure(aFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            enc.start()
            rec.startRecording()
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                rec.release()
                enc.stop(); enc.release()
                onMessage(Msg.AUDIO_UNSUPPORTED)
                return
            }
            audioRecord = rec
            audioEncoder = enc
            audioExpected = true
        } catch (e: Exception) {
            Log.e(TAG, "Internal audio setup failed", e)
            audioRecord?.let { try { it.release() } catch (_: Exception) {} }
            audioRecord = null
            audioEncoder?.let { try { it.release() } catch (_: Exception) {} }
            audioEncoder = null
            audioExpected = false
            onMessage(Msg.AUDIO_UNSUPPORTED)
        }
    }

    // ---------------------------------------------------------------- muxer

    private fun addTrack(video: Boolean, format: MediaFormat) {
        synchronized(muxerLock) {
            val m = muxer ?: return
            if (video) videoTrack = m.addTrack(format) else audioTrack = m.addTrack(format)
            tryStartMuxerLocked()
        }
    }

    private fun audioGaveUp() {
        synchronized(muxerLock) {
            audioExpected = false
            tryStartMuxerLocked()
        }
    }

    private fun tryStartMuxerLocked() {
        val m = muxer ?: return
        if (muxerStarted || videoTrack < 0) return
        if (audioExpected && audioTrack < 0) return
        m.start()
        muxerStarted = true
        for (p in pending) {
            val t = if (p.video) videoTrack else audioTrack
            if (t >= 0) {
                m.writeSampleData(t, p.data, p.info)
                sampleWritten = true
            }
        }
        pending.clear()
    }

    private fun writeSample(video: Boolean, buf: ByteBuffer, info: MediaCodec.BufferInfo) {
        synchronized(muxerLock) {
            val m = muxer ?: return
            if (!muxerStarted) {
                buf.position(info.offset)
                buf.limit(info.offset + info.size)
                val copy = ByteBuffer.allocate(info.size)
                copy.put(buf)
                copy.flip()
                val ci = MediaCodec.BufferInfo()
                ci.set(0, info.size, info.presentationTimeUs, info.flags)
                pending.add(Pending(video, copy, ci))
                return
            }
            val track = if (video) videoTrack else audioTrack
            if (track < 0) return
            buf.position(info.offset)
            buf.limit(info.offset + info.size)
            m.writeSampleData(track, buf, info)
            sampleWritten = true
        }
    }

    // ---------------------------------------------------------------- video

    private fun videoLoop() {
        val enc = videoEncoder ?: return
        val info = MediaCodec.BufferInfo()
        var eosSent = false
        var lastPts = -1L
        try {
            while (true) {
                if (!running && !eosSent) {
                    try { enc.signalEndOfInputStream() } catch (_: Exception) {}
                    eosSent = true
                }
                val idx = enc.dequeueOutputBuffer(info, 10_000)
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    addTrack(true, enc.outputFormat)
                } else if (idx >= 0) {
                    val buf = enc.getOutputBuffer(idx)
                    val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    val isKey = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                    if (buf != null && info.size > 0 && !isConfig) {
                        var write = !paused
                        if (write && waitKeyFrame) {
                            if (isKey) waitKeyFrame = false else write = false
                        }
                        if (write) {
                            var pts = info.presentationTimeUs - startUs - pausedTotalUs
                            if (pts < 0) pts = 0
                            if (pts <= lastPts) pts = lastPts + 1
                            lastPts = pts
                            val out = MediaCodec.BufferInfo()
                            out.set(info.offset, info.size, pts, info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME)
                            writeSample(true, buf, out)
                        }
                    }
                    enc.releaseOutputBuffer(idx, false)
                    if (eos) break
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Video loop failed", e)
            onMessage(Msg.ERR_START)
        }
    }

    // ---------------------------------------------------------------- audio

    private fun audioLoop() {
        val rec = audioRecord ?: return
        val enc = audioEncoder ?: return
        val info = MediaCodec.BufferInfo()
        val chunk = ByteArray(CHUNK_BYTES)
        var needAnchor = true
        var anchorUs = 0L
        var framesSinceAnchor = 0L
        var lastPts = -1L
        var failed = false
        try {
            while (running) {
                val n = rec.read(chunk, 0, chunk.size)
                if (n < 0) {
                    failed = true
                    onMessage(Msg.AUDIO_FAILED)
                    break
                }
                if (n == 0) continue
                if (paused) {
                    needAnchor = true
                    drainAudio(enc, info)
                    continue
                }
                val frames = n / BYTES_PER_FRAME
                if (needAnchor) {
                    anchorUs = nowUs() - startUs - pausedTotalUs - frames * 1_000_000L / SAMPLE_RATE
                    framesSinceAnchor = 0
                    needAnchor = false
                }
                var pts = anchorUs + framesSinceAnchor * 1_000_000L / SAMPLE_RATE
                framesSinceAnchor += frames
                if (pts < 0) pts = 0
                if (pts <= lastPts) pts = lastPts + 1
                lastPts = pts

                drainAudio(enc, info)
                val inIdx = enc.dequeueInputBuffer(10_000)
                if (inIdx >= 0) {
                    val ib = enc.getInputBuffer(inIdx)!!
                    ib.clear()
                    val len = min(n, ib.remaining())
                    ib.put(chunk, 0, len)
                    enc.queueInputBuffer(inIdx, 0, len, pts, 0)
                }
                drainAudio(enc, info)
            }

            if (failed && audioTrack < 0) {
                audioGaveUp()
                return
            }

            // Flush the encoder.
            var queued = false
            val deadline = System.currentTimeMillis() + 1500
            while (!queued && System.currentTimeMillis() < deadline) {
                val inIdx = enc.dequeueInputBuffer(20_000)
                if (inIdx >= 0) {
                    enc.queueInputBuffer(inIdx, 0, 0, max(lastPts + 1, 0), MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    queued = true
                } else {
                    drainAudio(enc, info)
                }
            }
            val end = System.currentTimeMillis() + 1500
            while (System.currentTimeMillis() < end) {
                if (drainAudio(enc, info)) break
                Thread.sleep(10)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Audio loop failed", e)
            if (audioTrack < 0) audioGaveUp()
        }
    }

    /** Returns true when end-of-stream was reached. */
    private fun drainAudio(enc: MediaCodec, info: MediaCodec.BufferInfo): Boolean {
        while (true) {
            val idx = enc.dequeueOutputBuffer(info, 0)
            if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                addTrack(false, enc.outputFormat)
            } else if (idx >= 0) {
                val buf = enc.getOutputBuffer(idx)
                val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                if (buf != null && info.size > 0 && !isConfig) {
                    var pts = info.presentationTimeUs
                    if (pts <= lastAudioOutPts) pts = lastAudioOutPts + 1
                    lastAudioOutPts = pts
                    val out = MediaCodec.BufferInfo()
                    out.set(info.offset, info.size, pts, 0)
                    writeSample(false, buf, out)
                }
                enc.releaseOutputBuffer(idx, false)
                if (eos) return true
            } else {
                return false
            }
        }
    }

    // ---------------------------------------------------------------- control

    fun pause() {
        if (!running || paused) return
        pauseStartUs = nowUs()
        paused = true
    }

    fun resume() {
        if (!running || !paused) return
        pausedTotalUs += nowUs() - pauseStartUs
        waitKeyFrame = true
        try {
            videoEncoder?.setParameters(Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            })
        } catch (_: Exception) {
        }
        paused = false
    }

    /** Stops recording and finalizes the file. Returns the saved Uri, or null if nothing was recorded. */
    fun stop(): Uri? {
        if (!running) return null
        running = false
        try { virtualDisplay?.release() } catch (_: Exception) {}
        virtualDisplay = null

        videoThread?.join(6000)
        audioThread?.join(6000)

        var ok = false
        synchronized(muxerLock) {
            if (!muxerStarted && videoTrack >= 0) {
                audioExpected = false
                try { tryStartMuxerLocked() } catch (_: Exception) {}
            }
            try {
                if (muxerStarted) {
                    muxer?.stop()
                    ok = sampleWritten
                }
            } catch (e: Exception) {
                Log.e(TAG, "Muxer stop failed", e)
                ok = false
            }
        }
        releaseAll()

        val uri = outputUri
        if (uri == null) return null
        return if (ok) {
            try {
                val v = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                context.contentResolver.update(uri, v, null, null)
                uri
            } catch (e: Exception) {
                Log.e(TAG, "Finalize failed", e)
                null
            }
        } else {
            try { context.contentResolver.delete(uri, null, null) } catch (_: Exception) {}
            null
        }
    }

    private fun releaseAll() {
        try { virtualDisplay?.release() } catch (_: Exception) {}
        virtualDisplay = null
        try { videoEncoder?.stop() } catch (_: Exception) {}
        try { videoEncoder?.release() } catch (_: Exception) {}
        videoEncoder = null
        try { inputSurface?.release() } catch (_: Exception) {}
        inputSurface = null
        try { audioRecord?.stop() } catch (_: Exception) {}
        try { audioRecord?.release() } catch (_: Exception) {}
        audioRecord = null
        try { audioEncoder?.stop() } catch (_: Exception) {}
        try { audioEncoder?.release() } catch (_: Exception) {}
        audioEncoder = null
        try { muxer?.release() } catch (_: Exception) {}
        muxer = null
        try { pfd?.close() } catch (_: Exception) {}
        pfd = null
    }
}
