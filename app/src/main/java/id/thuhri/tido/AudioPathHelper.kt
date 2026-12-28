package id.thuhri.tido

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.os.Build
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi

@OptIn(UnstableApi::class)
object AudioPathHelper {
    private const val PREFS = "tido_audio_peq"
    private const val KEY_PEQ = "peq_json"

    fun loadPeq(context: Context): PeqConfig {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_PEQ, null)
        return PeqConfig.fromJson(raw)
    }

    fun savePeq(context: Context, rawJson: String): PeqConfig {
        val cfg = PeqConfig.fromJson(rawJson)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_PEQ, cfg.toJson()).apply()
        return cfg
    }

    fun encodingName(enc: Int): String = when (enc) {
        C.ENCODING_PCM_16BIT -> "PCM 16-bit"
        C.ENCODING_PCM_24BIT -> "PCM 24-bit"
        C.ENCODING_PCM_32BIT -> "PCM 32-bit"
        C.ENCODING_PCM_FLOAT -> "PCM 32-bit Float"
        else -> if (enc == 0) "-" else "enc=$enc"
    }

    private fun toAndroidEnc(enc: Int): Int = when (enc) {
        C.ENCODING_PCM_16BIT -> AudioFormat.ENCODING_PCM_16BIT
        C.ENCODING_PCM_24BIT -> if (Build.VERSION.SDK_INT >= 31) AudioFormat.ENCODING_PCM_24BIT_PACKED else AudioFormat.ENCODING_PCM_16BIT
        C.ENCODING_PCM_32BIT -> if (Build.VERSION.SDK_INT >= 31) AudioFormat.ENCODING_PCM_32BIT else AudioFormat.ENCODING_PCM_FLOAT
        C.ENCODING_PCM_FLOAT -> AudioFormat.ENCODING_PCM_FLOAT
        else -> AudioFormat.ENCODING_INVALID
    }

    fun findUsbOut(context: Context): AudioDeviceInfo? {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull {
            it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_HEADSET
        }
    }

    fun applyUsbBitPerfect(context: Context, enable: Boolean, sampleRate: Int, media3Enc: Int): String {
        if (Build.VERSION.SDK_INT < 34) return "USB bit-perfect butuh Android 14+"
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val usb = findUsbOut(context) ?: return if (enable) "USB DAC tidak terdeteksi" else "Standar"
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        return try {
            if (!enable) {
                am.clearPreferredMixerAttributes(attrs, usb)
                "Standar (${usb.productName})"
            } else {
                val wantEnc = toAndroidEnc(media3Enc)
                val list = am.getSupportedMixerAttributes(usb)
                    .filter { it.mixerBehavior == android.media.AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT }
                val match = list.firstOrNull { it.format.sampleRate == sampleRate && it.format.encoding == wantEnc }
                    ?: list.firstOrNull { it.format.sampleRate == sampleRate }
                    ?: list.firstOrNull()
                if (match == null) "DAC tidak dukung bit-perfect (${usb.productName})"
                else if (am.setPreferredMixerAttributes(attrs, usb, match)) "USB bit-perfect ${match.format.sampleRate}Hz (${usb.productName})"
                else "Gagal set bit-perfect (${usb.productName})"
            }
        } catch (e: Exception) {
            "Bit-perfect err: ${e.javaClass.simpleName}"
        }
    }
}
