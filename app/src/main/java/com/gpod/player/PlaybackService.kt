package com.gpod.player

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Background playback: notification, lock screen, headset + Bluetooth controls. */
class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null
    private val mono = MonoAudioProcessor()
    // held strongly: SharedPreferences only keeps weak references to listeners
    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { sp, key ->
        if (key == "mono") mono.enabled = sp.getBoolean("mono", false)
    }

    override fun onCreate() {
        super.onCreate()
        val prefs = Prefs(this)
        mono.enabled = prefs.mono
        getSharedPreferences("gpod", Context.MODE_PRIVATE).registerOnSharedPreferenceChangeListener(prefListener)
        val renderers = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): AudioSink = DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                .setAudioProcessors(arrayOf<AudioProcessor>(mono))
                .build()
        }
        val player = ExoPlayer.Builder(this, renderers)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                /* handleAudioFocus = */ true,
            )
            .setHandleAudioBecomingNoisy(true) // pause when headphones unplug
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
        player.repeatMode = prefs.repeatMode
        player.shuffleModeEnabled = prefs.shuffle
        player.addListener(object : Player.Listener {
            override fun onRepeatModeChanged(repeatMode: Int) { prefs.repeatMode = repeatMode }
            override fun onShuffleModeEnabledChanged(enabled: Boolean) { prefs.shuffle = enabled }
        })

        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        session = MediaSession.Builder(this, player)
            .setSessionActivity(open)
            .setCallback(object : MediaSession.Callback {
                // Items crossing the controller boundary lose their URI; rebuild it.
                override fun onAddMediaItems(
                    mediaSession: MediaSession,
                    controller: MediaSession.ControllerInfo,
                    mediaItems: MutableList<MediaItem>,
                ): ListenableFuture<MutableList<MediaItem>> = Futures.immediateFuture(
                    mediaItems.map {
                        it.buildUpon().setUri(it.requestMetadata.mediaUri ?: Uri.parse(it.mediaId)).build()
                    }.toMutableList()
                )
            })
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_SLEEP) {
            session?.player?.run {
                pause()
                stop()
                clearMediaItems() // removes the media notification
            }
            stopSelf()
            return START_NOT_STICKY
        }
        return super.onStartCommand(intent, flags, startId)
    }

    companion object {
        const val ACTION_SLEEP = "com.gpod.player.SLEEP"
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    /** Swiping GPod away in Recents fully stops playback, like Exit. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        session?.player?.run {
            // remember where we were so reopening resumes at this spot
            if (mediaItemCount > 0) {
                Prefs(this@PlaybackService).queueCurrent = currentMediaItem?.mediaId ?: ""
                Prefs(this@PlaybackService).queuePosition = currentPosition
            }
            pause()
            stop()
            clearMediaItems()
        }
        stopSelf()
    }

    override fun onDestroy() {
        getSharedPreferences("gpod", Context.MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(prefListener)
        session?.run {
            player.release()
            release()
        }
        session = null
        super.onDestroy()
    }
}

/**
 * Mono audio: averages left and right into both channels of stereo PCM. Always active for
 * stereo input so it can be switched on and off mid-song without reconfiguring the sink.
 */
private class MonoAudioProcessor : BaseAudioProcessor() {
    @Volatile var enabled = false

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        val ok = inputAudioFormat.channelCount == 2 &&
            (inputAudioFormat.encoding == C.ENCODING_PCM_16BIT || inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT)
        return if (ok) inputAudioFormat else AudioProcessor.AudioFormat.NOT_SET
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val size = inputBuffer.remaining()
        if (size == 0) return
        val out = replaceOutputBuffer(size)
        val src = inputBuffer.order(ByteOrder.nativeOrder())
        if (!enabled) {
            out.put(src)
        } else if (inputAudioFormat.encoding == C.ENCODING_PCM_16BIT) {
            while (src.remaining() >= 4) {
                val m = ((src.short.toInt() + src.short.toInt()) / 2).toShort()
                out.putShort(m); out.putShort(m)
            }
        } else {
            while (src.remaining() >= 8) {
                val m = (src.float + src.float) * 0.5f
                out.putFloat(m); out.putFloat(m)
            }
        }
        inputBuffer.position(inputBuffer.limit())
        out.flip()
    }
}
