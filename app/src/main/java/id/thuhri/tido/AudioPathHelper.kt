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
import org.json.JSONArray
import org.json.JSONObject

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

    fun androidEncodingName(enc: Int): String = when (enc) {
        AudioFormat.ENCODING_PCM_8BIT -> "PCM 8-bit"
        AudioFormat.ENCODING_PCM_16BIT -> "PCM 16-bit"
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> "PCM 24-bit"
        AudioFormat.ENCODING_PCM_32BIT -> "PCM 32-bit"
        AudioFormat.ENCODING_PCM_FLOAT -> "PCM 32-bit Float"
        AudioFormat.ENCODING_IEC61937 -> "IEC61937"
        AudioFormat.ENCODING_AC3 -> "AC3"
        AudioFormat.ENCODING_E_AC3 -> "E-AC3"
        AudioFormat.ENCODING_E_AC3_JOC -> "E-AC3 JOC"
        AudioFormat.ENCODING_AC4 -> "AC-4"
        AudioFormat.ENCODING_DTS -> "DTS"
        AudioFormat.ENCODING_DTS_HD -> "DTS-HD"
        AudioFormat.ENCODING_DOLBY_TRUEHD -> "TrueHD"
        AudioFormat.ENCODING_MP3 -> "MP3"
        AudioFormat.ENCODING_AAC_LC -> "AAC-LC"
        AudioFormat.ENCODING_AAC_HE_V1 -> "HE-AAC v1"
        AudioFormat.ENCODING_AAC_HE_V2 -> "HE-AAC v2"
        else -> "enc=$enc"
    }

    private fun toAndroidEnc(enc: Int): Int = when (enc) {
        C.ENCODING_PCM_16BIT -> AudioFormat.ENCODING_PCM_16BIT
        C.ENCODING_PCM_24BIT -> if (Build.VERSION.SDK_INT >= 31) AudioFormat.ENCODING_PCM_24BIT_PACKED else AudioFormat.ENCODING_PCM_16BIT
        C.ENCODING_PCM_32BIT -> if (Build.VERSION.SDK_INT >= 31) AudioFormat.ENCODING_PCM_32BIT else AudioFormat.ENCODING_PCM_FLOAT
        C.ENCODING_PCM_FLOAT -> AudioFormat.ENCODING_PCM_FLOAT
        else -> AudioFormat.ENCODING_INVALID
    }

    private fun isUsbType(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_USB_DEVICE || type == AudioDeviceInfo.TYPE_USB_HEADSET

    private fun isBluetoothType(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            type == AudioDeviceInfo.TYPE_HEARING_AID ||
            type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
            type == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
            type == AudioDeviceInfo.TYPE_BLE_BROADCAST

    private fun isWiredType(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            type == AudioDeviceInfo.TYPE_LINE_ANALOG ||
            type == AudioDeviceInfo.TYPE_LINE_DIGITAL

    private fun outputTypeLabel(type: Int): String = when {
        isUsbType(type) -> "USB DAC"
        type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth A2DP"
        type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
            type == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
            type == AudioDeviceInfo.TYPE_BLE_BROADCAST -> "Bluetooth LE Audio"
        type == AudioDeviceInfo.TYPE_HEARING_AID -> "Bluetooth Hearing Aid"
        type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            type == AudioDeviceInfo.TYPE_LINE_ANALOG -> "DAC Internal (Jack/Wired)"
        type == AudioDeviceInfo.TYPE_LINE_DIGITAL -> "Digital Line Out"
        type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "DAC Internal (Speaker)"
        type == AudioDeviceInfo.TYPE_HDMI ||
            type == AudioDeviceInfo.TYPE_HDMI_ARC ||
            type == AudioDeviceInfo.TYPE_HDMI_EARC -> "HDMI"
        else -> "Output Lain ($type)"
    }

    fun findUsbOut(context: Context): AudioDeviceInfo? {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { isUsbType(it.type) }
    }

    fun findActiveOutput(context: Context): AudioDeviceInfo? {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
                val routed = am.getAudioDevicesForAttributes(attrs)
                if (routed.isNotEmpty()) return routed.firstOrNull { it.isSink } ?: routed.first()
            } catch (_: Exception) {}
        }
        val outs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return outs.firstOrNull { isUsbType(it.type) }
            ?: outs.firstOrNull { isBluetoothType(it.type) }
            ?: outs.firstOrNull { isWiredType(it.type) }
            ?: outs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            ?: outs.firstOrNull()
    }

    fun getAudioPathInfo(context: Context): String {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val usb = findUsbOut(context)
        val active = findActiveOutput(context)
        val ratesArr = JSONArray()
        val encsArr = JSONArray()
        if (active != null) {
            active.sampleRates.distinct().sorted().forEach { ratesArr.put(it) }
            active.encodings.map { androidEncodingName(it) }.distinct().forEach { encsArr.put(it) }
        }
        val nativeSr = try {
            am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull() ?: 0
        } catch (_: Exception) {
            0
        }
        val bpArr = JSONArray()
        if (Build.VERSION.SDK_INT >= 34 && active != null && isUsbType(active.type)) {
            try {
                am.getSupportedMixerAttributes(active)
                    .filter { it.mixerBehavior == android.media.AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT }
                    .map { "${it.format.sampleRate} Hz / ${androidEncodingName(it.format.encoding)}" }
                    .distinct()
                    .take(12)
                    .forEach { bpArr.put(it) }
            } catch (_: Exception) {}
        }
        return JSONObject()
            .put("sampleRate", PlaybackService.lastSampleRate)
            .put("channels", PlaybackService.lastChannels)
            .put("encoding", encodingName(PlaybackService.lastEncoding))
            .put("mixerStatus", PlaybackService.lastMixerStatus)
            .put("usbConnected", usb != null)
            .put("usbName", usb?.productName?.toString() ?: "")
            .put("outputType", if (active != null) outputTypeLabel(active.type) else "Tidak diketahui")
            .put("outputName", active?.productName?.toString()?.trim().orEmpty())
            .put("outputSampleRates", ratesArr)
            .put("outputEncodings", encsArr)
            .put("nativeSampleRate", nativeSr)
            .put("bitPerfectFormats", bpArr)
            .put("sdkInt", Build.VERSION.SDK_INT)
            .toString()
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
