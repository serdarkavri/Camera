package app.grapheneos.camera.isp

import android.content.Context
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * Video kaydı sırasında gerçek zamanlı konuşma odağı (Voice Focus) ve dış ortam/rüzgâr
 * gürültüsü bastırma yöneticisi:
 * - AudioManager.AudioRecordingCallback ile aktif kayıt oturumunun (AudioSessionId) kimliğini yakalar.
 * - Doğrudan kayıt oturumuna donanım hızlandırmalı NoiseSuppressor, AutomaticGainControl ve
 *   AcousticEchoCanceler DSP efektlerini bağlar.
 * - Ön/arka kameraya göre yönlü mikrofon (beamforming) ve rüzgâr bastırma parametrelerini uygular.
 */
class VideoAudioFocusManager(context: Context) {

    companion object {
        private const val TAG = "VideoAudioFocus"
    }

    enum class AudioFocusProfile(val label: String, val shortLabel: String) {
        VOICE_FOCUS("Ses Odağı (Konuşma)", "Ses Odağı"),
        WIND_REDUCE("Rüzgâr & Gürültü Kes", "Rüzgâr Kes"),
        NATURAL_STEREO("Doğal Stereo", "Stereo")
    }

    private val audioManager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    var profile: AudioFocusProfile = AudioFocusProfile.VOICE_FOCUS

    @Volatile
    private var isFrontCamera: Boolean = false

    @Volatile
    private var isRecordingActive: Boolean = false

    @Volatile
    private var attachedSessionId: Int = -1

    private var noiseSuppressor: NoiseSuppressor? = null
    private var autoGainControl: AutomaticGainControl? = null
    private var echoCanceler: AcousticEchoCanceler? = null

    var onDspStatusChanged: ((status: String) -> Unit)? = null

    private val recordingCallback = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) {
            if (!isRecordingActive || configs.isNullOrEmpty()) return
            // Kamera video kaydına ait en güncel ses oturumunu bul
            val target = configs.firstOrNull {
                it.clientAudioSource == MediaRecorder.AudioSource.CAMCORDER ||
                    it.clientAudioSource == MediaRecorder.AudioSource.MIC ||
                    it.clientAudioSource == MediaRecorder.AudioSource.VOICE_COMMUNICATION
            } ?: configs.firstOrNull() ?: return

            val sessionId = target.clientAudioSessionId
            if (sessionId > 0 && sessionId != attachedSessionId) {
                attachEffectsToSession(sessionId)
            }
        }
    }

    fun startForRecording(frontCamera: Boolean, selectedProfile: AudioFocusProfile) {
        isFrontCamera = frontCamera
        profile = selectedProfile
        isRecordingActive = true
        attachedSessionId = -1

        applyHalAudioParameters(active = true)

        try {
            audioManager.registerAudioRecordingCallback(recordingCallback, mainHandler)
            // Zaten başlamış oturum varsa hemen bağla
            audioManager.activeRecordingConfigurations?.let { activeList ->
                if (activeList.isNotEmpty()) {
                    recordingCallback.onRecordingConfigChanged(activeList.toMutableList())
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "AudioRecordingCallback kaydedilemedi", e)
        }
    }

    fun stopAndRelease() {
        isRecordingActive = false
        try {
            audioManager.unregisterAudioRecordingCallback(recordingCallback)
        } catch (_: Exception) {}

        releaseEffects()
        applyHalAudioParameters(active = false)
    }

    private fun attachEffectsToSession(sessionId: Int) {
        releaseEffects()
        attachedSessionId = sessionId

        if (profile == AudioFocusProfile.NATURAL_STEREO) {
            onDspStatusChanged?.invoke("Doğal Stereo")
            return
        }

        var nsActive = false
        var agcActive = false

        try {
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(sessionId)?.apply {
                    enabled = true
                    nsActive = enabled
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "NoiseSuppressor baglanamadi", e)
        }

        try {
            if (AutomaticGainControl.isAvailable()) {
                autoGainControl = AutomaticGainControl.create(sessionId)?.apply {
                    enabled = true
                    agcActive = enabled
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "AutomaticGainControl baglanamadi", e)
        }

        if (profile == AudioFocusProfile.VOICE_FOCUS) {
            try {
                if (AcousticEchoCanceler.isAvailable()) {
                    echoCanceler = AcousticEchoCanceler.create(sessionId)?.apply {
                        enabled = true
                    }
                }
            } catch (_: Exception) {}
        }

        val tag = when {
            nsActive && agcActive -> "${profile.shortLabel} • DSP"
            nsActive -> "${profile.shortLabel} • NR"
            else -> profile.shortLabel
        }
        Log.i(TAG, "Ses oturumu #$sessionId yapilandirildi: $tag")
        onDspStatusChanged?.invoke(tag)
    }

    private fun applyHalAudioParameters(active: Boolean) {
        try {
            if (!active) {
                audioManager.setParameters("noise_suppression=auto;wind_noise_reduction=off")
                return
            }
            val dir = if (isFrontCamera) "front" else "back"
            when (profile) {
                AudioFocusProfile.VOICE_FOCUS -> {
                    audioManager.setParameters(
                        "noise_suppression=on;wind_noise_reduction=on;camcorder_mic_dir=$dir"
                    )
                }
                AudioFocusProfile.WIND_REDUCE -> {
                    audioManager.setParameters(
                        "noise_suppression=on;wind_noise_reduction=on;camcorder_mic_dir=omni"
                    )
                }
                AudioFocusProfile.NATURAL_STEREO -> {
                    audioManager.setParameters(
                        "noise_suppression=off;wind_noise_reduction=off;camcorder_mic_dir=stereo"
                    )
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "AudioManager HAL parametreleri desteklenmedi", e)
        }
    }

    private fun releaseEffects() {
        attachedSessionId = -1
        try {
            noiseSuppressor?.enabled = false
            noiseSuppressor?.release()
        } catch (_: Exception) {}
        noiseSuppressor = null

        try {
            autoGainControl?.enabled = false
            autoGainControl?.release()
        } catch (_: Exception) {}
        autoGainControl = null

        try {
            echoCanceler?.enabled = false
            echoCanceler?.release()
        } catch (_: Exception) {}
        echoCanceler = null
    }
}
