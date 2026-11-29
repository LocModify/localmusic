package com.ztrongz.localmusic

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

class PlaybackService : MediaSessionService() {

    private var mediaSession: MediaSession? = null
    private var exoPlayer: ExoPlayer? = null

    // ----- Hẹn giờ tắt nhạc -----
    // Thời điểm hết giờ lưu ở SharedPreferences("sleep_deadline"): 0 = không hẹn, -1 = dừng khi hết bài, >0 = mốc thời gian (ms)
    private val sleepHandler = Handler(Looper.getMainLooper())
    private var sleepRunnable: Runnable? = null
    private var sleepAtEnd = false

    private fun saveSleepDeadline(value: Long) {
        getSharedPreferences("MusicAppPrefs", MODE_PRIVATE).edit().putLong("sleep_deadline", value).apply()
    }

    private fun cancelSleepTimer() {
        sleepRunnable?.let { sleepHandler.removeCallbacks(it) }
        sleepRunnable = null
        if (sleepAtEnd) {
            sleepAtEnd = false
            // trả lại cách dừng cuối bài theo chế độ lặp: lặp tắt = dừng sau mỗi bài
            exoPlayer?.let { it.pauseAtEndOfMediaItems = it.repeatMode == Player.REPEAT_MODE_OFF }
        }
        saveSleepDeadline(0L)
    }

    private fun setSleepTimer(minutes: Int) {
        cancelSleepTimer()
        val player = exoPlayer ?: return
        when {
            minutes > 0 -> {
                val delayMs = minutes * 60_000L
                val run = Runnable {
                    player.pause()
                    sleepRunnable = null
                    saveSleepDeadline(0L)
                }
                sleepRunnable = run
                sleepHandler.postDelayed(run, delayMs)
                saveSleepDeadline(System.currentTimeMillis() + delayMs)
            }
            minutes == -1 -> {
                // Dừng đúng lúc hết bài hiện tại (không phát sang bài kế)
                sleepAtEnd = true
                player.pauseAtEndOfMediaItems = true
                saveSleepDeadline(-1L)
            }
        }
    }

    companion object {
        private const val ACTION_SET_PAUSE_AT_END = "SET_PAUSE_AT_END"
        private const val ACTION_SHUFFLE = "ACTION_SHUFFLE"
        private const val ACTION_REPEAT = "ACTION_REPEAT"
        private const val ACTION_SLEEP_TIMER = "SLEEP_TIMER"   // args: minutes (>0 = sau N phút, -1 = hết bài này, 0 = tắt hẹn giờ)
    }

    override fun onCreate() {
        super.onCreate()

        val player = ExoPlayer.Builder(this)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .setUsage(C.USAGE_MEDIA)
                    .build(),
                true
            )
            .setHandleAudioBecomingNoisy(true)
            .build()

        player.repeatMode = Player.REPEAT_MODE_OFF
        player.shuffleModeEnabled = false
        exoPlayer = player

        // SỬA LỖI NÚT BỊ ĐẢO CHỖ Ở THÔNG BÁO:
        // Khi đang ở bài cuối (nhất là bật shuffle, repeat tắt) ExoPlayer báo "không có bài kế tiếp"
        // => hệ thống đẩy nút Shuffle vào ô "Next" và dịch các nút khác. Ta luôn báo là có thể
        // chuyển bài, và khi hết bài thì quay lại bài đầu thay vì đứng yên.
        val sessionPlayer = object : ForwardingPlayer(player) {
            override fun getAvailableCommands(): Player.Commands {
                return super.getAvailableCommands().buildUpon()
                    .add(Player.COMMAND_SEEK_TO_NEXT)
                    .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                    .add(Player.COMMAND_SEEK_TO_PREVIOUS)
                    .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                    .build()
            }

            override fun isCommandAvailable(command: Int): Boolean {
                return availableCommands.contains(command)
            }

            override fun seekToNext() = seekToNextMediaItem()

            override fun seekToNextMediaItem() {
                if (hasNextMediaItem()) {
                    super.seekToNextMediaItem()
                } else if (mediaItemCount > 0) {
                    // Hết danh sách: quay về bài đầu tiên theo thứ tự phát hiện tại
                    val first = currentTimeline.getFirstWindowIndex(shuffleModeEnabled)
                    if (first != C.INDEX_UNSET) seekTo(first, 0L)
                }
            }
        }

        // Lắng nghe sự thay đổi trạng thái của Player
        player.addListener(object : Player.Listener {
            override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
                updateAllControllers()
            }

            override fun onRepeatModeChanged(repeatMode: Int) {
                updateAllControllers()
            }

            // Hết bài rồi tạm dừng (do hẹn giờ "hết bài này") => xong việc hẹn giờ
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (sleepAtEnd && !playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) {
                    cancelSleepTimer()
                }
            }

            // Người dùng tự chuyển bài khi đang chờ "hết bài này" => hủy hẹn giờ cho đỡ nhầm
            override fun onMediaItemTransition(mediaItem: androidx.media3.common.MediaItem?, reason: Int) {
                if (sleepAtEnd) cancelSleepTimer()
            }
        })

        val session = MediaSession.Builder(this, sessionPlayer)
            .setCallback(object : MediaSession.Callback {
                override fun onConnect(
                    session: MediaSession,
                    controller: MediaSession.ControllerInfo
                ): MediaSession.ConnectionResult {
                    val sessionCommands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                        .add(SessionCommand(ACTION_SET_PAUSE_AT_END, Bundle.EMPTY))
                        .add(SessionCommand(ACTION_SLEEP_TIMER, Bundle.EMPTY))
                        .add(SessionCommand(ACTION_SHUFFLE, Bundle.EMPTY))
                        .add(SessionCommand(ACTION_REPEAT, Bundle.EMPTY))
                        .build()
                    return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                        .setAvailableSessionCommands(sessionCommands)
                        .build()
                }

                // SỬA LỖI ĐẢO NGƯỢC: Truyền session trực tiếp vào đây thay vì dùng biến toàn cục
                override fun onPostConnect(session: MediaSession, controller: MediaSession.ControllerInfo) {
                    super.onPostConnect(session, controller)
                    session.setCustomLayout(controller, buildCustomLayout(session.player))
                }

                override fun onCustomCommand(
                    session: MediaSession,
                    controller: MediaSession.ControllerInfo,
                    customCommand: SessionCommand,
                    args: Bundle
                ): ListenableFuture<SessionResult> {
                    when (customCommand.customAction) {
                        ACTION_SET_PAUSE_AT_END -> {
                            val pause = args.getBoolean("pause")
                            exoPlayer?.pauseAtEndOfMediaItems = pause
                        }
                        ACTION_SLEEP_TIMER -> {
                            setSleepTimer(args.getInt("minutes", 0))
                        }
                        ACTION_SHUFFLE -> {
                            session.player.shuffleModeEnabled = !session.player.shuffleModeEnabled
                        }
                        ACTION_REPEAT -> {
                            val currentMode = session.player.repeatMode
                            val newMode = when (currentMode) {
                                Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                                Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                                else -> Player.REPEAT_MODE_OFF
                            }
                            session.player.repeatMode = newMode
                        }
                        else -> return super.onCustomCommand(session, controller, customCommand, args)
                    }
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
            })
            .build()

        mediaSession = session
    }

    // Hàm tạo danh sách nút bấm (Tách riêng ra cho gọn)
    private fun buildCustomLayout(player: Player): List<CommandButton> {
        val shuffleIcon = if (player.shuffleModeEnabled) {
            R.drawable.ic_shuffle_on
        } else {
            R.drawable.ic_shuffle_off
        }

        val repeatIcon = when (player.repeatMode) {
            Player.REPEAT_MODE_ALL -> R.drawable.ic_repeat_all
            Player.REPEAT_MODE_ONE -> R.drawable.ic_repeat_one
            else -> R.drawable.ic_repeat_off
        }

        return listOf(
            CommandButton.Builder()
                .setDisplayName("Shuffle")
                .setIconResId(shuffleIcon)
                .setSessionCommand(SessionCommand(ACTION_SHUFFLE, Bundle.EMPTY))
                .build(),
            CommandButton.Builder()
                .setDisplayName("Repeat")
                .setIconResId(repeatIcon)
                .setSessionCommand(SessionCommand(ACTION_REPEAT, Bundle.EMPTY))
                .build()
        )
    }

    // Hàm cập nhật cho tất cả các controller đang kết nối
    private fun updateAllControllers() {
        val session = mediaSession ?: return
        val customLayout = buildCustomLayout(session.player)
        for (controller in session.connectedControllers) {
            session.setCustomLayout(controller, customLayout)
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? {
        return mediaSession
    }

    override fun onDestroy() {
        sleepRunnable?.let { sleepHandler.removeCallbacks(it) }
        saveSleepDeadline(0L)
        exoPlayer?.release()
        exoPlayer = null
        mediaSession?.release()
        mediaSession = null
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mediaSession?.player
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
    }
}