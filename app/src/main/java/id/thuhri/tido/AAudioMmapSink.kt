package id.thuhri.tido

import android.content.Context
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

@OptIn(UnstableApi::class)
class AAudioMmapSink(private val context: Context) {
    enum class SwitchEvent { NONE, TO_AAUDIO, TO_DEFAULT }

    @Volatile private var desiredEnabled: Boolean = false
    @Volatile private var playbackSpeed: Float = 1f
    @Volatile private var playbackPitch: Float = 1f
    private var sinkListener: AudioSink.Listener? = null

    private var handle: Long = 0L
    private var inRate: Int = 0
    private var inCh: Int = 0
    private var inEnc: Int = C.ENCODING_INVALID
    private var active: Boolean = false
    private var playing: Boolean = false
    private var volume: Float = 1f
    private var failedForRoute: Boolean = false
    private var lastRouteKey: String = ""

    private var startMediaTimeUs: Long = C.TIME_UNSET
    private var frameBase: Long = 0L
    private var writtenFrames: Long = 0L
    private var eos: Boolean = false
    private var eosEmptyMs: Long = 0L
    private var floatBuf: FloatArray = FloatArray(0)

    fun setListener(l: AudioSink.Listener?) { sinkListener = l }

    fun setDesiredEnabled(enable: Boolean) {
        if (desiredEnabled != enable) {
            desiredEnabled = enable
            failedForRoute = false
            if (!enable) {
                closeStream()
                AAudioMmapState.status = ""
            }
        }
    }

    fun isActive(): Boolean = active && handle != 0L

    fun setPlaybackParameters(params: PlaybackParameters) {
        playbackSpeed = params.speed
        playbackPitch = params.pitch
    }

    fun setVolume(vol: Float) {
        volume = vol.coerceIn(0f, 1f)
        val h = handle
        if (h != 0L) AAudioNative.nativeSetVolume(h, volume)
    }

    fun configure(fmt: Format) {
        val changed = inRate != fmt.sampleRate || inCh != fmt.channelCount || inEnc != fmt.pcmEncoding
        inRate = fmt.sampleRate
        inCh = fmt.channelCount
        inEnc = fmt.pcmEncoding
        if (changed) {
            closeStream()
            failedForRoute = false
        }
        startMediaTimeUs = C.TIME_UNSET
        frameBase = 0L
        writtenFrames = 0L
        eos = false
        eosEmptyMs = 0L
    }

    private fun checkEligible(): Pair<Boolean, String> {
        if (!desiredEnabled) return false to ""
        if (!AAudioNative.isSupported()) return false to "Tidak didukung"
        if (inRate <= 0 || inCh <= 0) return false to ""
        if (abs(playbackSpeed - 1f) > 0.01f || abs(playbackPitch - 1f) > 0.01f) {
            return false to "Fallback: Standar (speed/pitch)"
        }
        val activeDev = AudioPathHelper.findActiveOutput(context)
        val rk = AudioPathHelper.deviceKey(activeDev)
        if (rk != lastRouteKey) {
            lastRouteKey = rk
            failedForRoute = false
        }
        if (activeDev != null && AudioPathHelper.isBtType(activeDev.type)) {
            return false to "Dilewati (Bluetooth → Standar)"
        }
        val cfg = AudioPathHelper.loadPeq(context)
        if (cfg.bitPerfectUsb && AudioPathHelper.findUsbOut(context) != null) {
            return false to "Dilewati (USB Bit-Perfect aktif)"
        }
        if (failedForRoute) {
            return false to "Fallback: Standar (AAudio gagal)"
        }
        return true to ""
    }

    fun syncMode(isPlaying: Boolean, presentationTimeUs: Long): SwitchEvent {
        playing = isPlaying
        val (eligible, reason) = checkEligible()
        if (!eligible) {
            if (isActive()) {
                closeStream()
                AAudioMmapState.active = false
                AAudioMmapState.status = reason
                return SwitchEvent.TO_DEFAULT
            }
            if (desiredEnabled && reason.isNotEmpty()) AAudioMmapState.status = reason
            return SwitchEvent.NONE
        }
        if (handle != 0L && AAudioNative.nativeIsDisconnected(handle)) {
            closeStream()
            AAudioMmapState.active = false
        }
        if (handle == 0L) {
            if (!openStream()) {
                failedForRoute = true
                AAudioMmapState.active = false
                AAudioMmapState.status = "Fallback: Standar (err=${AAudioNative.nativeGetLastError()})"
                return SwitchEvent.TO_DEFAULT
            }
            startMediaTimeUs = presentationTimeUs
            frameBase = 0L
            writtenFrames = 0L
            eos = false
            eosEmptyMs = 0L
            if (isPlaying) AAudioNative.nativeStart(handle)
            return SwitchEvent.TO_AAUDIO
        }
        return SwitchEvent.NONE
    }

    private fun openStream(): Boolean {
        val h = AAudioNative.nativeOpen(inRate, inCh, true)
        if (h == 0L) return false
        handle = h
        active = true
        AAudioNative.nativeSetVolume(h, volume)
        val outSr = AAudioNative.nativeGetOutSampleRate(h)
        val outFmt = AAudioNative.nativeGetOutFormat(h)
        val sharing = AAudioNative.nativeGetSharingMode(h)
        val perf = AAudioNative.nativeGetPerfMode(h)
        val modeLbl = when {
            sharing == 0 && perf == 12 -> "Eksklusif (MMAP)"
            perf == 12 -> "Shared (Fast)"
            else -> "AAudio"
        }
        val fmtLbl = if (outFmt == 2) "PCM 32-bit Float" else "PCM 16-bit"
        AAudioMmapState.active = true
        AAudioMmapState.status = modeLbl
        AAudioMmapState.sampleRate = outSr
        AAudioMmapState.formatLabel = fmtLbl
        AAudioMmapState.modeLabel = modeLbl
        AAudioMmapState.xruns = 0
        DebugLog.i(context, "AAUD", "open $modeLbl out=${outSr}Hz $fmtLbl in=${inRate}Hz/${inCh}ch")
        return true
    }

    private fun closeStream() {
        val h = handle
        handle = 0L
        active = false
        if (h != 0L) {
            AAudioNative.nativeClose(h)
        }
        AAudioMmapState.active = false
        AAudioMmapState.sampleRate = 0
        AAudioMmapState.formatLabel = ""
        AAudioMmapState.modeLabel = ""
        AAudioMmapState.xruns = 0
    }

    fun play() {
        playing = true
        if (handle != 0L) AAudioNative.nativeStart(handle)
    }

    fun pause() {
        playing = false
        if (handle != 0L) AAudioNative.nativePause(handle)
    }

    fun handleDiscontinuity() {
        startMediaTimeUs = C.TIME_UNSET
    }

    fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long): Boolean {
        val h = handle
        if (h == 0L || !active) return false
        if (eos) {
            eos = false
            eosEmptyMs = 0L
            startMediaTimeUs = presentationTimeUs
            frameBase = AAudioNative.nativeGetPlayedFrames(h)
            writtenFrames = 0L
        } else if (startMediaTimeUs == C.TIME_UNSET) {
            startMediaTimeUs = presentationTimeUs
            frameBase = AAudioNative.nativeGetPlayedFrames(h)
            writtenFrames = 0L
        }
        if (playing) {
            AAudioNative.nativeStart(h)
        }
        val bps = when (inEnc) {
            C.ENCODING_PCM_16BIT -> 2
            C.ENCODING_PCM_24BIT -> 3
            C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 4
            else -> return true
        }
        val frameBytes = bps * inCh
        val availFrames = buffer.remaining() / frameBytes
        if (availFrames <= 0) return true

        val needed = availFrames * inCh
        if (floatBuf.size < needed) floatBuf = FloatArray(needed)

        val origOrder = buffer.order()
        val startPos = buffer.position()
        try {
            buffer.order(ByteOrder.LITTLE_ENDIAN)
            var idx = 0
            when (inEnc) {
                C.ENCODING_PCM_16BIT -> {
                    val s = 1f / 32768f
                    while (idx < needed) floatBuf[idx++] = buffer.short * s
                }
                C.ENCODING_PCM_24BIT -> {
                    val s = 1f / 8388608f
                    while (idx < needed) {
                        val b0 = buffer.get().toInt() and 0xFF
                        val b1 = buffer.get().toInt() and 0xFF
                        val b2 = buffer.get().toInt()
                        floatBuf[idx++] = ((b2 shl 16) or (b1 shl 8) or b0) * s
                    }
                }
                C.ENCODING_PCM_32BIT -> {
                    val s = 1f / 2147483648f
                    while (idx < needed) floatBuf[idx++] = buffer.int * s
                }
                C.ENCODING_PCM_FLOAT -> {
                    while (idx < needed) floatBuf[idx++] = buffer.float
                }
            }
        } finally {
            buffer.order(origOrder)
        }

        val wrote = AAudioNative.nativeWriteFloat(h, floatBuf, availFrames)
        if (wrote < 0) {
            buffer.position(startPos)
            closeStream()
            AAudioMmapState.status = "Stream terputus, reconnect..."
            return false
        }
        writtenFrames += wrote
        buffer.position(startPos + wrote * frameBytes)
        AAudioMmapState.xruns = AAudioNative.nativeGetXRunCount(h)
        if (wrote > 0 && playing) {
            sinkListener?.onPositionAdvancing(System.currentTimeMillis())
        }
        return wrote == availFrames
    }

    fun playToEndOfStream() {
        eos = true
    }

    fun isEnded(): Boolean {
        if (!eos) return false
        val h = handle
        if (h == 0L) return true
        val ring = AAudioNative.nativeGetRingFrames(h)
        if (ring > 0) {
            eosEmptyMs = 0L
            return false
        }
        val now = SystemClock.uptimeMillis()
        if (eosEmptyMs == 0L) eosEmptyMs = now
        return (now - eosEmptyMs) >= 120L
    }

    fun hasPendingData(): Boolean {
        val h = handle
        if (h == 0L) return false
        if (AAudioNative.nativeGetRingFrames(h) > 0) return true
        val played = (AAudioNative.nativeGetPlayedFrames(h) - frameBase).coerceAtLeast(0L)
        return writtenFrames > played
    }

    fun getCurrentPositionUs(sourceEnded: Boolean): Long {
        if (startMediaTimeUs == C.TIME_UNSET || inRate <= 0) return AudioSink.CURRENT_POSITION_NOT_SET
        val h = handle
        if (h == 0L) return startMediaTimeUs
        val played = (AAudioNative.nativeGetPlayedFrames(h) - frameBase).coerceAtLeast(0L)
        val clamped = if (sourceEnded && eos) played.coerceAtMost(writtenFrames) else played
        return startMediaTimeUs + (clamped * 1_000_000L) / inRate.toLong()
    }

    fun flush() {
        if (handle != 0L) AAudioNative.nativeFlush(handle)
        startMediaTimeUs = C.TIME_UNSET
        frameBase = 0L
        writtenFrames = 0L
        eos = false
        eosEmptyMs = 0L
    }

    fun reset() {
        closeStream()
        startMediaTimeUs = C.TIME_UNSET
        frameBase = 0L
        writtenFrames = 0L
        eos = false
        eosEmptyMs = 0L
        failedForRoute = false
        if (!desiredEnabled) AAudioMmapState.status = ""
    }
}
