package com.echo.xcast.webrtc

import android.util.Log
import com.echo.xcast.audio.*
import java.nio.ByteBuffer
import java.util.concurrent.locks.LockSupport
import org.webrtc.audio.JavaAudioDeviceModule

/** ADM producer-thread adapter. Oboe's callback only drains the native bounded PCM ring.
 * NetEq owns network buffering, PLC and rate correction; this ring does none of those. */
internal class WebRtcPcmOutput : JavaAudioDeviceModule.PcmOutput {
    private var sink: PcmAudioSink? = null
    private var rate = 48000
    private var oboeFailures = 0
    private var nextNs = 0L
    private var lastAllowed = false
    @Volatile var allowed = false
    @Volatile private var delay = 20
    @Volatile var timestampValid = false
        private set
    private var reportNs = 0L

    override fun open(sampleRate: Int, channels: Int): Boolean {
        if (channels != 2 || sampleRate !in listOf(44100, 48000)) return false
        rate = sampleRate
        return runCatching { sink = create(); nextNs = 0; true }.getOrElse {
            Log.e("WebcastAudio", "Output initialization failed", it); false
        }
    }
    private fun create(): PcmAudioSink {
        while (oboeFailures < 2) {
            try {
                val output = OboeAudioSink(rate, externallyClocked = true)
                try { Log.i("WebcastAudio", output.diagnostics()); return output }
                catch (failure: Exception) { output.close(); throw failure }
            } catch (failure: Exception) {
                oboeFailures++; Log.w("WebcastAudio", "Oboe open failed (attempt $oboeFailures)", failure)
            } catch (failure: LinkageError) {
                oboeFailures = 2; Log.w("WebcastAudio", "Oboe library unavailable", failure)
            }
        }
        return AudioTrackSink(rate).also { Log.i("WebcastAudio", it.diagnostics()) }
    }
    override fun write(pcm: ByteBuffer, bytes: Int): Int {
        if (Thread.currentThread().isInterrupted) return bytes
        return try {
            val now = System.nanoTime()
            if (nextNs == 0L || now - nextNs > 30_000_000) nextNs = now
            while (!Thread.currentThread().isInterrupted && System.nanoTime() < nextNs)
                LockSupport.parkNanos((nextNs - System.nanoTime()).coerceAtMost(2_000_000))
            nextNs += 10_000_000 // ADM requests exactly 10ms; never pull NetEq from the device callback.
            var output = checkNotNull(sink)
            try { output.checkHealth() }
            catch (failure: Exception) {
                if (oboeFailures >= 2) throw failure
                output.close(); oboeFailures++; output = create(); sink = output
                timestampValid = false
            }
            val audible = allowed
            if (lastAllowed != audible) { output.flush(); timestampValid = false; lastAllowed = audible }
            output.volume(if (audible) 1f else 0f)
            val atUs = System.nanoTime() / 1000
            val deadline = System.nanoTime() + 30_000_000
            while (pcm.hasRemaining() && !Thread.currentThread().isInterrupted) {
                val count = output.write(pcm, atUs, atUs)
                if (count == 0) {
                    if (System.nanoTime() >= deadline) {
                        // Retire failed hardware once; do not grow latency behind a stalled sink.
                        output.flush(); pcm.position(pcm.limit()); timestampValid = false
                        Log.w("WebcastAudio", "Output backpressure exceeded 30ms; discarded one PCM block")
                        break
                    }
                    LockSupport.parkNanos(1_000_000)
                }
            }
            val clock = output.clock()
            timestampValid = clock?.timestampValid == true
            delay = ((clock?.queuedDurationUs ?: 20_000) / 1000).toInt().coerceIn(0, 500)
            if (System.nanoTime() >= reportNs) {
                Log.d("WebcastAudio", "delayMs=$delay timestampValid=$timestampValid ${output.diagnostics()}")
                reportNs = System.nanoTime() + 2_000_000_000
            }
            bytes
        } catch (failure: Exception) {
            if (oboeFailures < 2) {
                Log.w("WebcastAudio", "Oboe write failed; reopening output", failure)
                runCatching { sink?.close() }; sink = null; oboeFailures++; timestampValid = false
                runCatching { sink = create(); write(pcm, bytes) }.getOrElse {
                    Log.e("WebcastAudio", "AudioTrack fallback failed", it); -1
                }
            } else { Log.e("WebcastAudio", "Output failed", failure); -1 }
        }
    }
    override fun delayMs(): Int = delay
    override fun close() {
        runCatching { sink?.close() }.onFailure { Log.w("WebcastAudio", "Output close failed", it) }
        sink = null; timestampValid = false; nextNs = 0
    }
}
