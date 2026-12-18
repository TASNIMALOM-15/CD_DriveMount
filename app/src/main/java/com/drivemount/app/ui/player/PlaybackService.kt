package com.drivemount.app.ui.player

import android.app.PendingIntent
import android.content.Intent
import android.os.Bundle
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.drivemount.app.DriveMountApp
import com.drivemount.app.MainActivity
import com.drivemount.app.R
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * ব্যাকগ্রাউন্ড প্লেব্যাক সার্ভিস (background-playback-kit-এর MediaSessionService পদ্ধতি)।
 *
 * কিটে প্লেয়ার সার্ভিসের ভেতরে বানানো হয়; আমাদের প্লেয়ারে লোকাল স্ট্রিমিং-সার্ভারের লিংক, সাবটাইটেল, অবস্থান-মনে-রাখা
 * ইত্যাদি লাগে এবং সেটা [PlaybackController]-এ থাকে (একই প্রসেস)। তাই এখানে সেই একই প্লেয়ারকে MediaSession-এ জুড়ে দেওয়া হয়:
 *  - নোটিফিকেশন (আগের/প্লে-পজ/পরের), লক-স্ক্রিন কন্ট্রোল, হেডফোন/ব্লুটুথ বাটন Media3 নিজেই সামলায়
 *  - ফোরগ্রাউন্ড সার্ভিস (mediaPlayback) থাকায় অ্যাপ বন্ধ/ব্যাকগ্রাউন্ডে গেলেও গান ও ভিডিওর শব্দ চলে
 */
@androidx.annotation.OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {

    private var mediaSession: MediaSession? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val app get() = application as DriveMountApp

    private val buttonListener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            if (events.containsAny(Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_REPEAT_MODE_CHANGED)) updateButtons()
        }
    }

    /** কার্ডের দুটি বাড়তি বাটন: favorite ও repeat */
    private fun updateButtons() {
        val session = mediaSession ?: return
        val buttons = ImmutableList.builder<CommandButton>()
        app.playback.currentMark()?.let { (key, _) ->
            val fav = key in app.mediaMarks.favorites.value
            buttons.add(button(FAVORITE, "Favorite", if (fav) R.drawable.ic_notif_favorite else R.drawable.ic_notif_favorite_border))
        }
        val icon = when (session.player.repeatMode) {
            Player.REPEAT_MODE_ONE -> R.drawable.ic_notif_repeat_one
            Player.REPEAT_MODE_ALL -> R.drawable.ic_notif_repeat_on
            else -> R.drawable.ic_notif_repeat
        }
        buttons.add(button(REPEAT, "Repeat", icon))
        session.setCustomLayout(buttons.build())
    }

    private fun button(action: String, label: String, icon: Int) = CommandButton.Builder()
        .setDisplayName(label)
        .setIconResId(icon)
        .setSessionCommand(SessionCommand(action, Bundle.EMPTY))
        .build()

    private val callback = object : MediaSession.Callback {
        override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
            val commands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                .add(SessionCommand(FAVORITE, Bundle.EMPTY))
                .add(SessionCommand(REPEAT, Bundle.EMPTY))
                .build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(commands)
                .build()
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle,
        ): ListenableFuture<SessionResult> {
            when (customCommand.customAction) {
                FAVORITE -> app.playback.currentMark()?.let { mark ->
                    scope.launch { app.mediaMarks.toggleFavorites(listOf(mark)) }
                }
                REPEAT -> session.player.repeatMode = when (session.player.repeatMode) {
                    Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                    Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                    else -> Player.REPEAT_MODE_OFF
                }
            }
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }
    }

    override fun onCreate() {
        super.onCreate()
        running = true
        val controller = (application as DriveMountApp).playback

        setMediaNotificationProvider(
            DefaultMediaNotificationProvider(this).apply { setSmallIcon(R.drawable.ic_stat_music) },
        )

        // নোটিফিকেশনে ট্যাপ করলে অ্যাপ খুলবে
        val sessionActivity = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        mediaSession = MediaSession.Builder(this, controller.player)
            .setSessionActivity(sessionActivity)
            .setCallback(callback)
            .build()
            .also { addSession(it) }
        controller.player.addListener(buttonListener)
        // favorite বদলালে (অ্যাপ বা কার্ড থেকে) আইকনও বদলায়
        scope.launch { app.mediaMarks.favorites.collect { updateButtons() } }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    /** অ্যাপ recents থেকে swipe করলে: গান/ভিডিও চললে চলতে থাকবে, না চললে সার্ভিস বন্ধ */
    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mediaSession?.player
        if (player == null ||
            !player.playWhenReady ||
            player.mediaItemCount == 0 ||
            player.playbackState == Player.STATE_ENDED
        ) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        running = false
        scope.cancel()
        mediaSession?.player?.removeListener(buttonListener)
        // প্লেয়ার নিজে release করা হয় না: সেটা অ্যাপের PlaybackController-এর, সার্ভিসের নয়
        mediaSession?.release()
        mediaSession = null
        super.onDestroy()
    }

    companion object {
        /**
         * true হলে অন্য অ্যাপ অডিও/মাইক নিলেও প্লেয়ার থামবে না (বাধাহীন প্লেব্যাক)।
         * false হলে ফোন কল বা অন্য অ্যাপের সময় নিজে পজ হবে।
         */
        const val PLAY_THROUGH_INTERRUPTIONS = true

        private const val FAVORITE = "com.drivemount.app.FAVORITE"
        private const val REPEAT = "com.drivemount.app.REPEAT"

        @Volatile
        var running = false
            private set
    }
}
