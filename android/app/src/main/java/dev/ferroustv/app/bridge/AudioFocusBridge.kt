package dev.ferroustv.app.bridge

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.util.Log

/**
 * Coordinates Android API 26+ [AudioFocusRequest] policies for media playback,
 * speech/voice notes, exclusive VoIP calls, and ducked notification chimes.
 */
class AudioFocusBridge(context: Context) {

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val focusLock = Any()
    private var activeRequest: AudioFocusRequest? = null
    private var activePriority: Int = PRIORITY_NONE

    private val defaultListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        Log.d(TAG, "Audio focus changed: $focusChange")
    }

    /** Requests long-term focus for video or audio media playback. */
    fun requestMediaFocus(
        listener: AudioManager.OnAudioFocusChangeListener = defaultListener,
        onFocusChange: ((Int) -> Unit)? = null
    ): Boolean {
        return request(
            priority = PRIORITY_MEDIA,
            focusGain = AudioManager.AUDIOFOCUS_GAIN,
            usage = AudioAttributes.USAGE_MEDIA,
            contentType = AudioAttributes.CONTENT_TYPE_MOVIE,
            listener = wrapListener(listener, onFocusChange)
        )
    }

    /** Requests transient focus for voice note playback or speech dictation. */
    fun requestSpeechFocus(
        listener: AudioManager.OnAudioFocusChangeListener = defaultListener,
        onFocusChange: ((Int) -> Unit)? = null
    ): Boolean {
        return request(
            priority = PRIORITY_SPEECH,
            focusGain = AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
            usage = AudioAttributes.USAGE_MEDIA,
            contentType = AudioAttributes.CONTENT_TYPE_SPEECH,
            listener = wrapListener(listener, onFocusChange)
        )
    }

    /** Requests exclusive transient focus for an active VoIP call. */
    fun requestVoipFocus(
        listener: AudioManager.OnAudioFocusChangeListener = defaultListener,
        onFocusChange: ((Int) -> Unit)? = null
    ): Boolean {
        return request(
            priority = PRIORITY_VOIP,
            focusGain = AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE,
            usage = AudioAttributes.USAGE_VOICE_COMMUNICATION,
            contentType = AudioAttributes.CONTENT_TYPE_SPEECH,
            listener = wrapListener(listener, onFocusChange)
        )
    }

    /** Requests brief ducking focus for incoming message chimes. */
    fun requestChimeFocus(
        listener: AudioManager.OnAudioFocusChangeListener = defaultListener,
        onFocusChange: ((Int) -> Unit)? = null
    ): Boolean {
        return request(
            priority = PRIORITY_CHIME,
            focusGain = AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
            usage = AudioAttributes.USAGE_NOTIFICATION,
            contentType = AudioAttributes.CONTENT_TYPE_SONIFICATION,
            listener = wrapListener(listener, onFocusChange)
        )
    }

    /** Releases the currently held audio focus request, if any. */
    fun abandonFocus() {
        val current = synchronized(focusLock) {
            val req = activeRequest
            activeRequest = null
            activePriority = PRIORITY_NONE
            req
        } ?: return
        audioManager.abandonAudioFocusRequest(current)
    }

    private fun wrapListener(
        listener: AudioManager.OnAudioFocusChangeListener,
        onFocusChange: ((Int) -> Unit)?
    ): AudioManager.OnAudioFocusChangeListener {
        return if (onFocusChange == null) {
            listener
        } else {
            AudioManager.OnAudioFocusChangeListener { focusChange ->
                listener.onAudioFocusChange(focusChange)
                onFocusChange(focusChange)
            }
        }
    }

    private fun request(
        priority: Int,
        focusGain: Int,
        usage: Int,
        contentType: Int,
        listener: AudioManager.OnAudioFocusChangeListener
    ): Boolean {
        synchronized(focusLock) {
            if (activeRequest != null && activePriority == PRIORITY_VOIP && priority < PRIORITY_VOIP) {
                Log.d(TAG, "Ignoring lower-priority audio focus request ($priority) during active VoIP call")
                return false
            }
        }

        val attributes = AudioAttributes.Builder()
            .setUsage(usage)
            .setContentType(contentType)
            .build()
        var requestRef: AudioFocusRequest? = null
        val wrappedListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
            if (focusChange == AudioManager.AUDIOFOCUS_LOSS) {
                synchronized(focusLock) {
                    if (requestRef != null && activeRequest === requestRef) {
                        activeRequest = null
                        activePriority = PRIORITY_NONE
                    }
                }
            }
            listener.onAudioFocusChange(focusChange)
        }
        val request = AudioFocusRequest.Builder(focusGain)
            .setAudioAttributes(attributes)
            .setAcceptsDelayedFocusGain(focusGain == AudioManager.AUDIOFOCUS_GAIN)
            .setOnAudioFocusChangeListener(wrappedListener)
            .build()
        requestRef = request

        val result = audioManager.requestAudioFocus(request)
        if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED ||
            result == AudioManager.AUDIOFOCUS_REQUEST_DELAYED
        ) {
            var accepted = true
            val toAbandon = synchronized(focusLock) {
                if (activeRequest != null && activePriority == PRIORITY_VOIP && priority < PRIORITY_VOIP) {
                    accepted = false
                    request
                } else {
                    val prev = activeRequest
                    activeRequest = request
                    activePriority = priority
                    prev
                }
            }
            if (toAbandon != null && (toAbandon !== request || !accepted)) {
                audioManager.abandonAudioFocusRequest(toAbandon)
            }
            return accepted && result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
        return false
    }

    companion object {
        private const val TAG = "AudioFocusBridge"
        private const val PRIORITY_NONE = 0
        private const val PRIORITY_CHIME = 1
        private const val PRIORITY_SPEECH = 2
        private const val PRIORITY_MEDIA = 3
        private const val PRIORITY_VOIP = 4
    }
}
