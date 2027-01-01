package com.mrboombastic.buwudzik.audio


import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import com.mrboombastic.buwudzik.utils.AppLogger
import java.io.ByteArrayOutputStream
import java.io.File

enum class ChannelMode {
    LEFT, RIGHT, MIX
}

/**
 * Converts audio files to PCM Unsigned 8-bit, 8kHz, Mono
 */
class AudioConverter(private val context: Context) {

    companion object {
        private const val TAG = "AudioConverter"
        const val SAMPLE_RATE = 8000
        const val PADDING_BOUNDARY = 512
        const val END_VALUE = 0x00.toByte()
        const val PADDING_VALUE = 0xFF.toByte()

        fun saveAsWav(pcmData: ByteArray, file: File) {
            val header = ByteArray(44)
            val totalDataLen = pcmData.size.toLong()
            val byteRate = SAMPLE_RATE * 1 // 8 bit mono
            val totalAudioLen = totalDataLen + 36

            header[0] = 'R'.code.toByte()
            header[1] = 'I'.code.toByte()
            header[2] = 'F'.code.toByte()
            header[3] = 'F'.code.toByte()
            header[4] = (totalAudioLen and 0xff).toByte()
            header[5] = ((totalAudioLen shr 8) and 0xff).toByte()
            header[6] = ((totalAudioLen shr 16) and 0xff).toByte()
            header[7] = ((totalAudioLen shr 24) and 0xff).toByte()
            header[8] = 'W'.code.toByte()
            header[9] = 'A'.code.toByte()
            header[10] = 'V'.code.toByte()
            header[11] = 'E'.code.toByte()
            header[12] = 'f'.code.toByte()
            header[13] = 'm'.code.toByte()
            header[14] = 't'.code.toByte()
            header[15] = ' '.code.toByte()
            header[16] = 16
            header[17] = 0
            header[18] = 0
            header[19] = 0
            header[20] = 1 // Format = PCM
            header[21] = 0
            header[22] = 1 // Channels = 1
            header[23] = 0
            header[24] = (SAMPLE_RATE and 0xff).toByte()
            header[25] = ((SAMPLE_RATE shr 8) and 0xff).toByte()
            header[26] = ((SAMPLE_RATE shr 16) and 0xff).toByte()
            header[27] = ((SAMPLE_RATE shr 24) and 0xff).toByte()
            header[28] = (byteRate and 0xff).toByte()
            header[29] = ((byteRate shr 8) and 0xff).toByte()
            header[30] = (0).toByte()
            header[31] = (0).toByte()
            header[32] = 1 // Block align
            header[33] = 0
            header[34] = 8 // Bits per sample
            header[35] = 0
            header[36] = 'd'.code.toByte()
            header[37] = 'a'.code.toByte()
            header[38] = 't'.code.toByte()
            header[39] = 'a'.code.toByte()
            header[40] = (totalDataLen and 0xff).toByte()
            header[41] = ((totalDataLen shr 8) and 0xff).toByte()
            header[42] = ((totalDataLen shr 16) and 0xff).toByte()
            header[43] = ((totalDataLen shr 24) and 0xff).toByte()

            val fos = java.io.FileOutputStream(file)
            fos.write(header)
            fos.write(pcmData)
            fos.close()
        }
    }

    data class ConversionResult(
        val pcmData: ByteArray, val durationMs: Long, val originalSampleRate: Int,
        /** The same sound as 16-bit samples (for IMA ADPCM on the modified firmware). */
        val pcm16: ShortArray? = null
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (javaClass != other?.javaClass) return false
            other as ConversionResult
            return pcmData.contentEquals(other.pcmData) && durationMs == other.durationMs && originalSampleRate == other.originalSampleRate
        }

        override fun hashCode(): Int {
            var result = pcmData.contentHashCode()
            result = 31 * result + durationMs.hashCode()
            result = 31 * result + originalSampleRate
            return result
        }
    }

    /**
     * Convert an audio file to PCM U8 8kHz mono
     */
    fun convertToPcm(
        uri: Uri,
        startMs: Long = 0,
        durationMs: Long = 3000,
        channelMode: ChannelMode = ChannelMode.MIX,
        targetRate: Int = SAMPLE_RATE,
        speakerTuning: Boolean = false,
        liftHighs: Boolean = targetRate >= 16000,
        onProgress: (Float) -> Unit = {}
    ): ConversionResult {
        val extractor = MediaExtractor()
        extractor.setDataSource(context, uri, null)

        var audioTrackIdx = -1
        var audioFormat: MediaFormat? = null

        for (i in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(i)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: ""
            if (mime.startsWith("audio/")) {
                audioTrackIdx = i
                audioFormat = format
                break
            }
        }

        if (audioTrackIdx < 0 || audioFormat == null) {
            throw IllegalArgumentException("No audio track found")
        }

        extractor.selectTrack(audioTrackIdx)

        if (startMs > 0) {
            extractor.seekTo(startMs * 1000, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
        }

        val mime = audioFormat.getString(MediaFormat.KEY_MIME)!!
        val originalSampleRate = audioFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val channels = audioFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)

        AppLogger.d(TAG, "Source: $mime, $originalSampleRate Hz, $channels ch")

        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(audioFormat, null, null, 0)
        codec.start()

        // All mono samples are collected first and resampled once at the end: resampling each
        // decoder buffer on its own restarted the position every buffer (small glitches and drift).
        var mono = ShortArray(1 shl 18); var monoSize = 0
        val begun = System.currentTimeMillis()
        val info = MediaCodec.BufferInfo()
        val endTimeUs = (startMs + durationMs) * 1000
        var inputDone = false
        var outputDone = false

        var decodingSampleRate = originalSampleRate
        var decodingChannels = channels
        // Usually 16-bit; Android hands over 24/32-bit and float files as they are, which played as loud noise.
        var encoding = android.media.AudioFormat.ENCODING_PCM_16BIT
        fun toPcm16(b: java.nio.ByteBuffer, size: Int): ShortArray {
            b.order(java.nio.ByteOrder.nativeOrder())
            val at = b.position()
            return when (encoding) {
                android.media.AudioFormat.ENCODING_PCM_FLOAT -> ShortArray(size / 4) { (b.getFloat(at + it * 4) * 32767f).toInt().coerceIn(-32768, 32767).toShort() }
                21 /* ENCODING_PCM_24BIT_PACKED */ -> ShortArray(size / 3) { ((b.get(at + it * 3 + 1).toInt() and 0xff) or (b.get(at + it * 3 + 2).toInt() shl 8)).toShort() }
                22 /* ENCODING_PCM_32BIT */ -> ShortArray(size / 4) { (b.getInt(at + it * 4) shr 16).toShort() }
                android.media.AudioFormat.ENCODING_PCM_8BIT -> ShortArray(size) { (((b.get(at + it).toInt() and 0xff) - 128) shl 8).toShort() }
                else -> ShortArray(size / 2).also { b.asShortBuffer().get(it) }
            }
        }
        fun readEncoding(f: MediaFormat) {
            if (f.containsKey(MediaFormat.KEY_PCM_ENCODING)) encoding = f.getInteger(MediaFormat.KEY_PCM_ENCODING)
        }
        try {
        readEncoding(codec.outputFormat)

        while (!outputDone) {
            // All free places are filled before looking for sound: one at a time left the decoder waiting.
            while (!inputDone) {
                val inputIdx = codec.dequeueInputBuffer(0)
                if (inputIdx < 0) break
                run {
                    val inputBuffer = codec.getInputBuffer(inputIdx)!!
                    val sampleSize = extractor.readSampleData(inputBuffer, 0)

                    if (sampleSize < 0 || extractor.sampleTime > endTimeUs) {
                        codec.queueInputBuffer(
                            inputIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                        )
                        inputDone = true
                    } else {
                        codec.queueInputBuffer(inputIdx, 0, sampleSize, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }

            val outputIdx = codec.dequeueOutputBuffer(info, 10000)
            if (outputIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val newFormat = codec.outputFormat
                decodingSampleRate = newFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                decodingChannels = newFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                readEncoding(newFormat)
                AppLogger.d(
                    TAG,
                    "Output format changed: $decodingSampleRate Hz, $decodingChannels ch"
                )
            } else if (outputIdx >= 0) {
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                    outputDone = true
                }

                // The empty last piece has time 0: the bar fell back to the start and then jumped to 70 %.
                if (durationMs > 0 && info.size > 0) onProgress(((info.presentationTimeUs / 1000 - startMs).toFloat() / durationMs).coerceIn(0f, 1f))
                if (info.size > 0) {
                    val outputBuffer = codec.getOutputBuffer(outputIdx)!!
                    val pcm16 = toPcm16(outputBuffer, info.size)

                    val monoSamples = if (decodingChannels > 1) {
                        ShortArray(pcm16.size / decodingChannels) { i ->
                            when (channelMode) {
                                ChannelMode.LEFT -> pcm16[i * decodingChannels]
                                ChannelMode.RIGHT -> if (decodingChannels > 1) pcm16[i * decodingChannels + 1] else pcm16[i * decodingChannels]
                                ChannelMode.MIX -> {
                                    var sum = 0
                                    for (c in 0 until decodingChannels) {
                                        sum += pcm16[i * decodingChannels + c]
                                    }
                                    (sum / decodingChannels).toShort()
                                }
                            }
                        }
                    } else {
                        pcm16
                    }

                    if (monoSize + monoSamples.size > mono.size) mono = mono.copyOf(maxOf(mono.size * 2, monoSize + monoSamples.size))
                    monoSamples.copyInto(mono, monoSize); monoSize += monoSamples.size
                }

                codec.releaseOutputBuffer(outputIdx, false)
            }
        }

        } finally { // also after an error: a decoder left open blocks the next conversions
            try { codec.stop() } catch (_: Exception) {}
            codec.release()
            extractor.release()
        }

        val src = mono.copyOf(monoSize)
        val decoded = System.currentTimeMillis()
        var resampled = if (decodingSampleRate != targetRate) resampleSinc(src, decodingSampleRate, targetRate) else src
        // The decoder ends on a whole frame, a little past the chosen end; cut there before the
        // fade out, so the longest choice fits the clock and still ends softly.
        val wanted = (durationMs * targetRate / 1000).toInt()
        if (resampled.size > wanted && wanted > 0) resampled = resampled.copyOf(wanted)
        if (speakerTuning) resampled = tuneForClockSpeaker(resampled, targetRate, liftHighs)
        // Fade in 5 ms and out 30 ms: the clock repeats the sound, and a jump between the last
        // and the first sample is heard as a click or bang at every repeat.
        run {
            val fi = (targetRate * 5 / 1000).coerceAtMost(resampled.size / 2)
            val fo = (targetRate * 30 / 1000).coerceAtMost(resampled.size / 2)
            for (i in 0 until fi) resampled[i] = (resampled[i] * i / fi).toShort()
            for (i in 0 until fo) { val k = resampled.size - 1 - i; resampled[k] = (resampled[k] * i / fo).toShort() }
        }
        val pcmData = ByteArray(resampled.size) { ((resampled[it].toInt() + 32768) shr 8).coerceIn(0, 255).toByte() }
        val actualDurationMs = (pcmData.size * 1000L) / targetRate
        AppLogger.i(TAG, "Output: ${pcmData.size} bytes, ${actualDurationMs}ms; unpacked in ${decoded - begun} ms, made ready in ${System.currentTimeMillis() - decoded} ms")

        return ConversionResult(pcmData, actualDurationMs, originalSampleRate, resampled)
    }

    /**
     * Shapes a sound for the clock's small speaker. Measured 2026-12-23 from recordings of the
     * clock: the original Qingping alarm puts its energy at 600-1200 Hz with clear highs and
     * sounds clean; our ringtones had most energy at 300-600 Hz, where the small case resonates
     * and blurs notes (heard as "echo"; the fade-out speed was the same in all recordings).
     * 1) cut below 600 Hz (4th order), 2) lift 2 kHz by 4 dB, 3) at 16 kHz also lift 3.2 kHz
     * by 4 dB (8 kHz files stop at 4 kHz), 4) raise to full level (peak at 95%).
     */
    private fun tuneForClockSpeaker(x: ShortArray, rate: Int, liftHighs: Boolean): ShortArray {
        if (x.isEmpty()) return x
        val y = DoubleArray(x.size) { x[it].toDouble() }
        fun biquad(b0: Double, b1: Double, b2: Double, a0: Double, a1: Double, a2: Double) {
            var x1 = 0.0; var x2 = 0.0; var y1 = 0.0; var y2 = 0.0
            for (i in y.indices) {
                val v = y[i]
                val o = (b0 * v + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2) / a0
                x2 = x1; x1 = v; y2 = y1; y1 = o; y[i] = o
            }
        }
        fun peaking(f: Double, db: Double, q: Double) {
            val a = Math.pow(10.0, db / 40); val w = 2 * Math.PI * f / rate; val al = kotlin.math.sin(w) / (2 * q); val c = kotlin.math.cos(w)
            biquad(1 + al * a, -2 * c, 1 - al * a, 1 + al / a, -2 * c, 1 - al / a)
        }
        // RBJ cookbook filters
        run { // high-pass 600 Hz, Q 0.707, two passes = 4th order
            val w = 2 * Math.PI * 600 / rate; val al = kotlin.math.sin(w) / (2 * 0.707); val c = kotlin.math.cos(w)
            repeat(2) { biquad((1 + c) / 2, -(1 + c), (1 + c) / 2, 1 + al, -2 * c, 1 - al) }
        }
        peaking(2000.0, 4.0, 0.9)
        if (liftHighs) {
            peaking(3200.0, 4.0, 0.8)
            // High shelf +6 dB from 4.5 kHz: soft recordings (the pianos) hold almost nothing up there,
            // the original alarm keeps it about 17 dB down. The clock plays it (32 kHz PWM, 16 kHz samples).
            val a = Math.pow(10.0, 6.0 / 40); val w = 2 * Math.PI * 4500 / rate; val c = kotlin.math.cos(w)
            val al = kotlin.math.sin(w) / 2 * kotlin.math.sqrt(2.0); val sa = 2 * kotlin.math.sqrt(a) * al
            biquad(a * ((a + 1) + (a - 1) * c + sa), -2 * a * ((a - 1) + (a + 1) * c), a * ((a + 1) + (a - 1) * c - sa),
                (a + 1) - (a - 1) * c + sa, 2 * ((a - 1) - (a + 1) * c), (a + 1) - (a - 1) * c - sa)
        }
        AppLogger.d(TAG, "speaker tuning: cut below 600 Hz, +4 dB at 2 kHz" + if (liftHighs) ", +4 dB at 3.2 kHz, +6 dB above 4.5 kHz" else "")
        // Gentle compressor (threshold 20 dB below the peak, 3:1, attack 5 ms, release 150 ms):
        // quiet passages come up, so alarms sound fuller and louder at the same volume.
        run {
            val pk = y.maxOf { kotlin.math.abs(it) }.coerceAtLeast(1.0)
            val att = kotlin.math.exp(-1.0 / (0.005 * rate)); val rel = kotlin.math.exp(-1.0 / (0.15 * rate))
            val thr = Math.pow(10.0, -20.0 / 20); var env = 0.0
            for (i in y.indices) {
                val v = y[i] / pk; val m = kotlin.math.abs(v)
                env = if (m > env) att * env + (1 - att) * m else rel * env + (1 - rel) * m
                val g = if (env <= thr) 1.0 else thr * Math.pow(env / thr, 1.0 / 3.0) / env
                y[i] = v * g * pk
            }
        }
        // Look-ahead limiter (2 ms ahead, release 60 ms): piano hammer strikes and drum hits are short
        // peaks far above the rest; at full scale they overdrive the small speaker ("banging").
        // The level is turned down smoothly just before each peak, so nothing is clipped or bent
        // (no added distortion) and the body of the sound ends up about 4-5 dB louder.
        run {
            val peak = y.maxOf { kotlin.math.abs(it) }.coerceAtLeast(1.0)
            val la = (rate * 2 / 1000).coerceAtLeast(1)
            val thr = 0.45
            val rel = kotlin.math.exp(-1.0 / (0.06 * rate))
            // peak of the next [la] samples, from a running window (deque of indexes)
            val m = DoubleArray(y.size) { kotlin.math.abs(y[it]) / peak }
            val ahead = DoubleArray(y.size)
            val dq = ArrayDeque<Int>()
            for (k in y.size - 1 downTo 0) {
                while (dq.isNotEmpty() && m[dq.last()] <= m[k]) dq.removeLast()
                dq.addLast(k)
                while (dq.first() > k + la) dq.removeFirst()
                ahead[k] = m[dq.first()]
            }
            var g = 1.0; var cut = 0
            for (k in y.indices) {
                val need = if (ahead[k] > thr) thr / ahead[k] else 1.0
                g = if (need < g) need else rel * g + (1 - rel) * need
                if (g < 0.89) cut++
                y[k] = y[k] / peak * g
            }
            AppLogger.d(TAG, "look-ahead limiter: level lowered over %.0f%% of the sound".format(cut * 100.0 / y.size))
        }
        val top = y.maxOf { kotlin.math.abs(it) }.coerceAtLeast(1e-9)
        val g = 0.92 * 32767 / top
        return ShortArray(y.size) { (y[it] * g).toInt().coerceIn(-32768, 32767).toShort() }
    }

    /**
     * Band-limited resampling (windowed sinc, 16 taps each side, Blackman window): removes the
     * high tones that can't be played at the new rate instead of folding them back as noise.
     */
    internal fun resampleSinc(input: ShortArray, inRate: Int, outRate: Int): ShortArray {
        if (input.isEmpty()) return input
        val ratio = inRate.toDouble() / outRate
        val cutoff = minOf(1.0, 1.0 / ratio) * 0.95
        val half = 16
        val outSize = (input.size / ratio).toInt()
        val out = ShortArray(outSize)
        val reach = (half / cutoff).toInt() + 1
        // The filter's values repeat: for 48 -> 5 kHz there are only 5 different sets. Worked out once each,
        // not for every sample (a 3 minute song took 54 s to prepare on the owner's older phone).
        fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)
        val g = gcd(inRate, outRate)
        val up = outRate / g; val down = inRate / g
        val taps = 2 * reach + 1
        val sets = Array(up) { phase ->
            val part = phase.toDouble() / up // where between two input samples
            val w = DoubleArray(taps) { n ->
                val x = (n - reach - part) * cutoff
                if (kotlin.math.abs(x) >= half) 0.0 else {
                    val t = x / half
                    val win = 0.42 + 0.5 * kotlin.math.cos(Math.PI * t) + 0.08 * kotlin.math.cos(2 * Math.PI * t)
                    val sinc = if (x == 0.0) 1.0 else kotlin.math.sin(Math.PI * x) / (Math.PI * x)
                    sinc * win
                }
            }
            w
        }
        val sums = DoubleArray(up) { sets[it].sum() }
        for (i in 0 until outSize) {
            val at = i.toLong() * down
            val c = (at / up).toInt(); val phase = (at % up).toInt()
            val w = sets[phase]; val first = c - reach
            var acc = 0.0; var wsum = sums[phase]
            if (first >= 0 && c + reach < input.size) {
                for (n in 0 until taps) acc += input[first + n] * w[n]
            } else {
                wsum = 0.0
                for (n in 0 until taps) { val k = first + n; if (k >= 0 && k < input.size) { acc += input[k] * w[n]; wsum += w[n] } }
            }
            out[i] = (if (wsum != 0.0) acc / wsum else 0.0).toInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }

    private fun resample(input: ShortArray, inputRate: Int): ShortArray {
        val ratio = inputRate.toDouble() / SAMPLE_RATE
        val outputSize = (input.size / ratio).toInt()
        val output = ShortArray(outputSize)

        for (i in 0 until outputSize) {
            val srcPos = i * ratio
            val srcIdx = srcPos.toInt()
            val frac = srcPos - srcIdx

            val sample1 = input.getOrElse(srcIdx) { input.last() }
            val sample2 = input.getOrElse(srcIdx + 1) { input.last() }

            output[i] = (sample1 + (sample2 - sample1) * frac).toInt().toShort()
        }

        return output
    }

    /**
     * Add padding to align to a block boundary.
     * The first 2 bytes are 0x00 (end marker); the rest are 0xFF (silence).
     */
    fun addPadding(data: ByteArray): ByteArray {
        val remainder = data.size % PADDING_BOUNDARY
        if (remainder == 0) return data

        val paddingNeeded = PADDING_BOUNDARY - remainder
        val padding = ByteArray(paddingNeeded) { i ->
            if (i == 0) END_VALUE else PADDING_VALUE
        }

        return data + padding
    }

}



