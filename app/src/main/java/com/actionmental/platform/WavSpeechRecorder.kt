package com.actionmental.platform

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.log10

/** Thrown when a recording never rose above the noise floor; uploading it would only cost money. */
internal class SilentAudioException : IllegalStateException("No speech level captured")

/** One recording: [aac] is what gets uploaded when the encoder worked, [wav] is the lossless fallback. */
internal class SpeechTake(val wav: File, val aac: File?) {
    val upload: File get() = aac ?: wav
    val fallback: File? get() = wav.takeIf { aac != null }
    fun delete() { wav.delete(); aac?.delete() }
}

/** Visible-session, bounded PCM capture, compressed on the fly. No network or service is involved. */
internal class WavSpeechRecorder(
    private val file: File,
    private val onComplete: (Result<SpeechTake>) -> Unit,
) : AutoCloseable {
    private val stopped = AtomicBoolean(false)
    private val discarded = AtomicBoolean(false)
    private val aacFile = File(file.parentFile, file.nameWithoutExtension + ".aac")
    @Volatile private var audio: AudioRecord? = null

    /** Latest input level in 0..1, written by the capture thread and sampled by the UI per frame. */
    @Volatile var level: Float = 0f
        private set
    private var sessionId = 0

    /**
     * True when the system feeds this capture silence instead of the microphone: the privacy toggle,
     * another app holding the mic, or a background restriction. Reads keep succeeding in that case,
     * so without asking the system a silenced take would only look like a quiet room.
     */
    fun silenced(audioManager: android.media.AudioManager): Boolean {
        val id = sessionId.takeIf { audio != null } ?: return false
        return runCatching {
            audioManager.activeRecordingConfigurations.any { it.clientAudioSessionId == id && it.isClientSilenced }
        }.getOrDefault(false)
    }

    @SuppressLint("MissingPermission")
    fun start() {
        val minimum = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        check(minimum > 0) { "Unsupported audio format" }
        val recorder = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minimum, 16_384))
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            error("Microphone unavailable")
        }
        audio = recorder
        sessionId = recorder.audioSessionId
        try {
            recorder.startRecording()
            check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
        } catch (error: Exception) {
            audio = null
            recorder.release()
            throw error
        }
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
            capture(recorder)
        }, "speech-wav-capture").start()
    }

    private fun capture(recorder: AudioRecord) {
        val result = runCatching {
            var size = 0
            var loudest = 0
            val compressed = OptionalAac(aacFile)
            try {
                // Buffered writes: ~16 short reads per second become a handful of disk writes.
                BufferedOutputStream(FileOutputStream(file), 64 * 1024).use { output ->
                    output.write(ByteArray(HEADER_BYTES))
                    val buffer = ByteArray(READ_BYTES)
                    while (!stopped.get() && size < MAX_DATA_BYTES) {
                        val count = recorder.read(buffer, 0, minOf(buffer.size, MAX_DATA_BYTES - size))
                        if (count < 0 && !stopped.get()) error("Microphone read failed")
                        if (count <= 0) break
                        val aligned = count - count % 2
                        val peak = peak(buffer, aligned)
                        if (peak > loudest) loudest = peak
                        level = levelOf(peak)
                        output.write(buffer, 0, aligned)
                        compressed.write(buffer, aligned)
                        size += aligned
                    }
                }
                check(size > 0) { "No audio captured" }
                if (loudest < SILENCE_PEAK) throw SilentAudioException()
                RandomAccessFile(file, "rw").use { it.write(wavHeader(size)) }
                SpeechTake(file, compressed.finish())
            } catch (error: Throwable) {
                compressed.discard()
                throw error
            }
        }
        level = 0f
        audio = null
        runCatching { recorder.stop() }
        recorder.release()
        Handler(Looper.getMainLooper()).post {
            if (discarded.get()) { file.delete(); aacFile.delete() }
            else {
                if (result.isFailure) file.delete()
                onComplete(result)
            }
        }
    }

    fun stop() {
        stopped.set(true)
        runCatching { audio?.stop() }
    }

    override fun close() {
        discarded.set(true)
        stop()
        // The writer owns deletion until its file handle has closed.
        if (audio == null) { file.delete(); aacFile.delete() }
    }

    /** The compressed copy is best effort: any encoder failure drops it and the WAV is uploaded instead. */
    private class OptionalAac(private val target: File) {
        private var output: OutputStream? = null
        private var encoder: AdtsEncoder? = runCatching {
            val stream = BufferedOutputStream(FileOutputStream(target), 16 * 1024)
            output = stream
            AdtsEncoder(stream)
        }.getOrElse { discard(); null }

        fun write(pcm: ByteArray, count: Int) {
            val active = encoder ?: return
            runCatching { active.write(pcm, count) }.onFailure { discard() }
        }

        fun finish(): File? {
            val active = encoder ?: return null
            return runCatching {
                active.finish()
                active.close()
                output!!.close()
                target.takeIf { it.length() > 0 }
            }.getOrNull() ?: run { discard(); null }
        }

        fun discard() {
            encoder?.let { runCatching { it.close() } }
            encoder = null
            output?.let { runCatching { it.close() } }
            output = null
            target.delete()
        }
    }

    /** Streams 16 kHz mono PCM into ADTS AAC-LC: about an eighth of the WAV size to upload. */
    private class AdtsEncoder(private val output: OutputStream) : AutoCloseable {
        private val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        private val info = MediaCodec.BufferInfo()
        private var frame = ByteArray(1024)
        private var samples = 0L

        init {
            try {
                codec.configure(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 1).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, AAC_BIT_RATE)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, READ_BYTES)
                }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                codec.start()
            } catch (error: Exception) {
                codec.release()
                throw error
            }
        }

        fun write(pcm: ByteArray, count: Int) {
            var offset = 0
            while (offset < count) {
                val index = codec.dequeueInputBuffer(CODEC_WAIT_US)
                if (index < 0) { drain(false); continue }
                val buffer = codec.getInputBuffer(index)!!
                buffer.clear()
                val size = minOf(buffer.remaining(), count - offset) and 1.inv()
                buffer.put(pcm, offset, size)
                codec.queueInputBuffer(index, 0, size, samples * 1_000_000 / SAMPLE_RATE, 0)
                samples += size / 2
                offset += size
            }
            drain(false)
        }

        fun finish() {
            var index = -1
            repeat(MAX_WAITS) { if (index < 0) { index = codec.dequeueInputBuffer(CODEC_WAIT_US); if (index < 0) drain(false) } }
            check(index >= 0) { "Encoder stalled" }
            codec.queueInputBuffer(index, 0, 0, samples * 1_000_000 / SAMPLE_RATE, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            drain(true)
        }

        private fun drain(untilEnd: Boolean) {
            var waits = 0
            while (true) {
                val index = codec.dequeueOutputBuffer(info, if (untilEnd) CODEC_WAIT_US else 0)
                if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (!untilEnd) return
                    check(++waits < MAX_WAITS) { "Encoder stalled" }
                    continue
                }
                if (index < 0) continue
                val buffer = codec.getOutputBuffer(index)!!
                if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                    if (frame.size < info.size) frame = ByteArray(info.size)
                    buffer.position(info.offset)
                    buffer.get(frame, 0, info.size)
                    output.write(adtsHeader(info.size))
                    output.write(frame, 0, info.size)
                }
                codec.releaseOutputBuffer(index, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
            }
        }

        override fun close() {
            runCatching { codec.stop() }
            codec.release()
        }
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val MAX_SECONDS = 120
        const val MAX_DATA_BYTES = SAMPLE_RATE * 2 * MAX_SECONDS
        private const val HEADER_BYTES = 44
        /** 64 ms per read: smooth enough for a level meter, cheap enough to never matter. */
        private const val READ_BYTES = SAMPLE_RATE * 2 * 64 / 1000
        /** About -54 dBFS; below this for the whole take there was nothing to transcribe. */
        internal const val SILENCE_PEAK = 64
        private const val FLOOR_DB = -50f
        private const val AAC_BIT_RATE = 32_000
        private const val CODEC_WAIT_US = 10_000L
        private const val MAX_WAITS = 200

        /** Largest absolute 16-bit little-endian sample in the first [count] bytes. */
        internal fun peak(buffer: ByteArray, count: Int): Int {
            var max = 0
            var i = 0
            while (i + 1 < count) {
                val sample = abs((buffer[i].toInt() and 0xFF) or (buffer[i + 1].toInt() shl 8))
                if (sample > max) max = sample
                i += 2
            }
            return max
        }

        /** Peak to a perceptual 0..1 scale: -50 dBFS and below is 0, full scale is 1. */
        internal fun levelOf(peak: Int): Float {
            if (peak <= 0) return 0f
            val db = 20f * log10(peak.coerceAtMost(32_767) / 32_767f)
            return ((db - FLOOR_DB) / -FLOOR_DB).coerceIn(0f, 1f)
        }

        internal fun wavHeader(dataBytes: Int): ByteArray {
            require(dataBytes in 0..MAX_DATA_BYTES && dataBytes % 2 == 0)
            return java.nio.ByteBuffer.allocate(HEADER_BYTES).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                .put("RIFF".toByteArray(Charsets.US_ASCII)).putInt(36 + dataBytes)
                .put("WAVEfmt ".toByteArray(Charsets.US_ASCII)).putInt(16)
                .putShort(1.toShort()).putShort(1.toShort()).putInt(SAMPLE_RATE)
                .putInt(SAMPLE_RATE * 2).putShort(2.toShort()).putShort(16.toShort())
                .put("data".toByteArray(Charsets.US_ASCII)).putInt(dataBytes).array()
        }

        /** 7-byte ADTS header for one AAC-LC, 16 kHz, mono frame of [payload] bytes, no CRC. */
        internal fun adtsHeader(payload: Int): ByteArray {
            val length = payload + 7
            require(length < 1 shl 13)
            return byteArrayOf(
                0xFF.toByte(), 0xF1.toByte(),
                // profile LC (1) << 6 | sampling index 8 (16 kHz) << 2 | channel config high bit (0)
                ((1 shl 6) or (8 shl 2)).toByte(),
                ((1 shl 6) or (length shr 11)).toByte(),
                ((length shr 3) and 0xFF).toByte(),
                (((length and 7) shl 5) or 0x1F).toByte(),
                0xFC.toByte(),
            )
        }
    }
}
