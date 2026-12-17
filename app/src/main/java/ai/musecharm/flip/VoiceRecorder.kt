package ai.musecharm.flip

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/** Push-to-talk recorder: 16 kHz mono PCM16, returned as a WAV voice note (max 60 s, under the SDK's 2 MiB). */
class VoiceRecorder(private val onLevel: (Float) -> Unit) {
    @Volatile private var running = false
    private var thread: Thread? = null
    private val pcm = ByteArrayOutputStream()

    @SuppressLint("MissingPermission")
    fun start() {
        if (running) return
        pcm.reset()
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, RATE))
        running = true
        rec.startRecording()
        thread = Thread {
            val buf = ShortArray(RATE / 20)
            val bytes = ByteBuffer.allocate(buf.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            while (running && pcm.size() < MAX_BYTES) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) continue
                bytes.clear()
                var sum = 0.0
                for (i in 0 until n) { bytes.putShort(buf[i]); sum += buf[i] * buf[i].toDouble() }
                pcm.write(bytes.array(), 0, n * 2)
                onLevel((sqrt(sum / n) / 6000.0).coerceIn(0.0, 1.0).toFloat())
            }
            rec.stop(); rec.release()
            running = false
        }.also { it.start() }
    }

    /** Stop and return the WAV, or null when it was too short to be speech. */
    fun stop(): ByteArray? {
        running = false
        thread?.join(1000)
        val data = pcm.toByteArray()
        if (data.size < RATE * 2 * 4 / 10) return null   // under 0.4 s
        return wav(data)
    }

    private fun wav(data: ByteArray): ByteArray {
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()).putInt(36 + data.size).put("WAVE".toByteArray())
        h.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
            .putInt(RATE).putInt(RATE * 2).putShort(2).putShort(16)
        h.put("data".toByteArray()).putInt(data.size)
        return h.array() + data
    }

    companion object {
        const val RATE = 16_000
        private const val MAX_BYTES = RATE * 2 * 60
    }
}
