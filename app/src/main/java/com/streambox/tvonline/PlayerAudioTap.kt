package com.streambox.tvonline

import android.media.AudioFormat
import android.os.ParcelFileDescriptor
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

private data class PlayerPcmFormat(
    val sampleRateHz: Int,
    val channelCount: Int,
    val encoding: Int
)

/** Copies decoded player PCM to a non-blocking pipe for Android's speech recognizer. */
@OptIn(UnstableApi::class)
class PlayerAudioTap : TeeAudioProcessor.AudioBufferSink {
    val audioProcessor: AudioProcessor = TeeAudioProcessor(this)

    private val lock = Any()
    @Volatile private var pcmFormat: PlayerPcmFormat? = null
    private var activeSession: AudioPipeSession? = null

    override fun flush(sampleRateHz: Int, channelCount: Int, encoding: Int) {
        val newFormat = PlayerPcmFormat(sampleRateHz, channelCount, encoding)
        val sessionToClose = synchronized(lock) {
            val previous = pcmFormat
            pcmFormat = newFormat
            if (previous != null && previous != newFormat) {
                activeSession.also { activeSession = null }
            } else {
                null
            }
        }
        sessionToClose?.close()
    }

    override fun handleBuffer(buffer: ByteBuffer) {
        val session = synchronized(lock) { activeSession } ?: return
        if (!buffer.hasRemaining()) return
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        session.offer(bytes)
    }

    fun openAudioSource(): PlayerAudioInput? {
        val format = pcmFormat ?: return null
        if (format.sampleRateHz <= 0 || format.channelCount <= 0 || format.encoding != AudioFormat.ENCODING_PCM_16BIT) {
            return null
        }

        synchronized(lock) {
            if (activeSession != null) return null
            val pipe = try {
                ParcelFileDescriptor.createPipe()
            } catch (_: IOException) {
                return null
            }
            val session = AudioPipeSession(pipe[1])
            activeSession = session
            session.start()
            return PlayerAudioInput(
                readDescriptor = pipe[0],
                sampleRateHz = format.sampleRateHz,
                channelCount = format.channelCount,
                encoding = format.encoding
            ) {
                closeSession(session)
            }
        }
    }

    fun stopActiveSession() {
        val session = synchronized(lock) {
            activeSession.also { activeSession = null }
        }
        session?.close()
    }

    private fun closeSession(session: AudioPipeSession) {
        synchronized(lock) {
            if (activeSession === session) activeSession = null
        }
        session.close()
    }
}

class PlayerAudioInput internal constructor(
    val readDescriptor: ParcelFileDescriptor,
    val sampleRateHz: Int,
    val channelCount: Int,
    val encoding: Int,
    private val closeSession: () -> Unit
) : Closeable {
    private val closed = AtomicBoolean(false)

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        closeSession()
        runCatching { readDescriptor.close() }
    }
}

private class AudioPipeSession(writeDescriptor: ParcelFileDescriptor) {
    private val queue = ArrayBlockingQueue<ByteArray>(128)
    private val closed = AtomicBoolean(false)
    private val stopSignal = ByteArray(0)
    private val output = ParcelFileDescriptor.AutoCloseOutputStream(writeDescriptor)
    private val writerThread = Thread({
        try {
            while (true) {
                val chunk = queue.take()
                if (chunk === stopSignal) break
                output.write(chunk)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: IOException) {
            // The recognizer can close its read end when a session is cancelled.
        } finally {
            runCatching { output.close() }
        }
    }, "StreamBox-player-audio").apply { isDaemon = true }

    fun start() = writerThread.start()

    fun offer(chunk: ByteArray) {
        if (closed.get()) return
        if (!queue.offer(chunk)) {
            queue.poll()
            queue.offer(chunk)
        }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        queue.clear()
        queue.offer(stopSignal)
        writerThread.interrupt()
    }
}
