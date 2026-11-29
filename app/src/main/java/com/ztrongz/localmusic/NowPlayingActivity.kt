package com.ztrongz.localmusic

import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.drawable.ColorDrawable
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.TypedValue
import android.widget.LinearLayout
import androidx.cardview.widget.CardView
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.Button
import android.widget.ImageView
import android.widget.PopupWindow
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import org.json.JSONArray
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors

class NowPlayingActivity : AppCompatActivity() {

    private lateinit var rootLayout: SwipeableConstraintLayout
    private lateinit var bgOverlay: View
    private lateinit var contentContainer: View
    private lateinit var btnMinimize: ImageView
    private lateinit var btnPlayPause: ImageView
    private lateinit var btnNext: ImageView
    private lateinit var btnPrevious: ImageView
    private lateinit var btnShuffle: ImageView
    private lateinit var btnRepeat: ImageView
    private lateinit var btnPlaylistTop: ImageView // Thêm biến cho nút Hàng đợi
    private lateinit var imgAlbumArt: ImageView
    private lateinit var txtSongTitle: TextView
    private lateinit var txtArtist: TextView
    private lateinit var txtCurrentTime: TextView
    private lateinit var txtTotalTime: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var btnFavoriteTop: ImageView
    private lateinit var btnFavoriteBottom: Button

    // Hiệu ứng ảnh bìa
    private val effectAnimators = mutableListOf<ObjectAnimator>()
    private var coverSpinAnimator: ObjectAnimator? = null
    private var playGlowAnimator: ObjectAnimator? = null

    private lateinit var controllerFuture: ListenableFuture<MediaController>
    private var controller: MediaController? = null
    private val handler = Handler(Looper.getMainLooper())
    private var isUserSeeking = false

    // Biến quản lý Popup thông báo để không bị đè lên nhau
    private var customPopup: PopupWindow? = null

    // Menu dấu 3 chấm (và các bảng con: hẹn giờ, tốc độ)
    private var menuPopup: PopupWindow? = null

    private class MenuRow(
        val text: String,
        val iconRes: Int = 0,
        val color: Int = Color.parseColor("#1F1B2E"),
        val onClick: () -> Unit
    )

    // ----- Ảnh bìa: giải mã ở luồng nền để đổi bài không bị giật -----
    private val artExecutor = Executors.newSingleThreadExecutor()
    private val artCache = LruCache<String, Bitmap>(8)   // giữ vài ảnh bìa đã xử lý
    private var lastArtUri: String? = null               // bài đang hiển thị ảnh bìa
    private val ART_TARGET_PX = 900                      // cạnh ngắn tối đa của ảnh bìa sau khi thu nhỏ (px)

    // Các hiệu ứng đang bị tạm dừng vì bảng Danh sách phát mở (để trả lại đúng khi đóng bảng)
    private val pausedByQueue = mutableListOf<ObjectAnimator>()
    private var queueOpen = false

    private val defaultArtworkBytes: ByteArray by lazy {
        val bmp = BitmapFactory.decodeResource(resources, R.drawable.bg_cover_default)
        val stream = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 90, stream)
        stream.toByteArray()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_now_playing)

        rootLayout = findViewById(R.id.rootLayout)
        bgOverlay = findViewById(R.id.bg_overlay)
        contentContainer = findViewById(R.id.content_container)
        btnMinimize = findViewById(R.id.btnMinimize)
        btnPlayPause = findViewById(R.id.btnPlayPause)
        btnNext = findViewById(R.id.btnNext)
        btnPrevious = findViewById(R.id.btnPrevious)
        btnShuffle = findViewById(R.id.btnShuffle)
        btnRepeat = findViewById(R.id.btnRepeat)
        btnPlaylistTop = findViewById(R.id.btnPlaylistTop) // Ánh xạ nút Hàng đợi
        imgAlbumArt = findViewById(R.id.imgAlbumArt)
        txtSongTitle = findViewById(R.id.txtSongTitle)
        txtArtist = findViewById(R.id.txtArtist)
        txtCurrentTime = findViewById(R.id.txtCurrentTime)
        txtTotalTime = findViewById(R.id.txtTotalTime)
        seekBar = findViewById(R.id.seekBar)
        btnFavoriteTop = findViewById(R.id.btnFavoriteTop)
        btnFavoriteBottom = findViewById(R.id.btnFavoriteBottom)

        setupCoverEffects()

        btnMinimize.setOnClickListener { closeActivity() }

        // MỞ BOTTOM SHEET HÀNG ĐỢI
        btnPlaylistTop.setOnClickListener { openQueue() }

        // NÚT 3 CHẤM Ở GÓC TRÊN
        findViewById<View>(R.id.btnMoreTop).setOnClickListener { showMoreMenu(it) }

        rootLayout.onSwipeDownListener = {
            closeActivity()
        }

        rootLayout.onDragProgressListener = { progress ->
            bgOverlay.alpha = progress
            contentContainer.alpha = progress
        }

        btnFavoriteTop.setOnClickListener { toggleFavorite() }
        btnFavoriteBottom.setOnClickListener { toggleFavorite() }

        connectController()
    }

    private fun openQueue() {
        val bottomSheet = QueueBottomSheet()
        // Bảng đang che màn hình: tạm dừng các hiệu ứng lặp phía sau cho nhẹ máy, đóng bảng thì chạy lại
        pauseEffectsForQueue()
        bottomSheet.onDismissed = { resumeEffectsAfterQueue() }
        bottomSheet.show(supportFragmentManager, "QueueBottomSheet")
    }

    private fun setupCoverEffects() {
        val density = resources.displayMetrics.density

        coverSpinAnimator = ObjectAnimator.ofFloat(findViewById<View>(R.id.cardCoverInner), View.ROTATION, 0f, 360f).apply {
            duration = 20000
            interpolator = LinearInterpolator()
            repeatCount = ObjectAnimator.INFINITE
            start()
            pause()
        }
        effectAnimators.add(coverSpinAnimator!!)

        playGlowAnimator = ObjectAnimator.ofPropertyValuesHolder(
            findViewById<View>(R.id.vPlayGlow),
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.12f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.12f),
            PropertyValuesHolder.ofFloat(View.ALPHA, 1f, 0.55f)
        ).apply {
            duration = 1400
            interpolator = AccelerateDecelerateInterpolator()
            repeatCount = ObjectAnimator.INFINITE
            repeatMode = ObjectAnimator.REVERSE
            start()
            pause()
        }
        effectAnimators.add(playGlowAnimator!!)

        val orbit1 = findViewById<View>(R.id.vOrbit1)
        val orbit2 = findViewById<View>(R.id.vOrbit2)
        effectAnimators.add(spin(orbit1, orbit1.rotation, orbit1.rotation + 360f, 40000))
        effectAnimators.add(spin(orbit2, orbit2.rotation, orbit2.rotation - 360f, 55000))

        val glow = findViewById<View>(R.id.vGlow)
        for (prop in listOf(View.SCALE_X, View.SCALE_Y)) {
            val a = ObjectAnimator.ofFloat(glow, prop, 1f, 1.06f).apply {
                duration = 1800
                interpolator = AccelerateDecelerateInterpolator()
                repeatCount = ObjectAnimator.INFINITE
                repeatMode = ObjectAnimator.REVERSE
                start()
            }
            effectAnimators.add(a)
        }

        val notes = listOf(R.id.note1, R.id.note2, R.id.note3, R.id.note4)
        val durations = listOf(2200L, 2600L, 3000L, 2400L)
        notes.forEachIndexed { i, id ->
            val v = findViewById<View>(id)
            val baseY = v.translationY
            val a = ObjectAnimator.ofFloat(v, View.TRANSLATION_Y, baseY, baseY - 14 * density).apply {
                duration = durations[i]
                interpolator = AccelerateDecelerateInterpolator()
                repeatCount = ObjectAnimator.INFINITE
                repeatMode = ObjectAnimator.REVERSE
                start()
            }
            effectAnimators.add(a)
        }
    }

    private fun pauseEffectsForQueue() {
        queueOpen = true
        pausedByQueue.clear()
        for (an in effectAnimators) {
            if (an.isRunning && !an.isPaused) {
                an.pause()
                pausedByQueue.add(an)
            }
        }
    }

    private fun resumeEffectsAfterQueue() {
        for (an in pausedByQueue) {
            if (an.isPaused) an.resume()
        }
        pausedByQueue.clear()
        queueOpen = false
        // Đồng bộ lại theo trạng thái phát hiện tại (ví dụ đang tạm dừng thì xoay/glow phải đứng yên)
        updatePlayPauseIcon(controller?.isPlaying ?: false)
    }

    private fun spin(v: View, from: Float, to: Float, ms: Long): ObjectAnimator =
        ObjectAnimator.ofFloat(v, View.ROTATION, from, to).apply {
            duration = ms
            interpolator = LinearInterpolator()
            repeatCount = ObjectAnimator.INFINITE
            start()
        }

    private fun closeActivity() {
        finish()
        overridePendingTransition(0, R.anim.slide_down)
    }

    private fun connectController() {
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        controllerFuture = MediaController.Builder(this, token).buildAsync()
        controllerFuture.addListener({
            controller = controllerFuture.get()
            controller?.addListener(playerListener)
            
            // Gửi lệnh khôi phục trạng thái dừng cuối bài
            updatePauseAtEnd(controller?.repeatMode == Player.REPEAT_MODE_OFF)
            
            updateUI()
            startSeekBarUpdater()
            setupControlButtons()
        }, MoreExecutors.directExecutor())
    }

    // Hàm gửi lệnh xuống Service để bật/tắt tính năng dừng cuối bài
    private fun updatePauseAtEnd(pause: Boolean) {
        controller?.sendCustomCommand(
            SessionCommand("SET_PAUSE_AT_END", Bundle.EMPTY),
            Bundle().apply { putBoolean("pause", pause) }
        )
    }

    private fun setupControlButtons() {
        val c = controller ?: return

        btnPlayPause.setOnClickListener {
            if (c.isPlaying) c.pause() else c.play()
        }

        btnNext.setOnClickListener { c.seekToNextMediaItem() }
        btnPrevious.setOnClickListener { c.seekToPreviousMediaItem() }

        // Xử lý nút Shuffle
        btnShuffle.setOnClickListener {
            val newState = !c.shuffleModeEnabled
            c.shuffleModeEnabled = newState
            updateShuffleRepeatUI(newState, c.repeatMode)
            
            val msg = if (newState) "Bật xáo trộn" else "Tắt xáo trộn"
            showCustomPopup(msg)
        }

        // Xử lý nút Repeat
        btnRepeat.setOnClickListener {
            val nextMode = when (c.repeatMode) {
                Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                else -> Player.REPEAT_MODE_OFF
            }
            c.repeatMode = nextMode
            
            // Gửi lệnh bật/tắt dừng cuối bài
            updatePauseAtEnd(nextMode == Player.REPEAT_MODE_OFF)
            
            updateShuffleRepeatUI(c.shuffleModeEnabled, nextMode)

            val msg = when (nextMode) {
                Player.REPEAT_MODE_OFF -> "Lặp lại tắt"
                Player.REPEAT_MODE_ALL -> "Lặp lại tất cả"
                Player.REPEAT_MODE_ONE -> "Lặp lại 1 bài"
                else -> "Lặp lại tắt"
            }
            showCustomPopup(msg)
        }

        updateShuffleRepeatUI(c.shuffleModeEnabled, c.repeatMode)

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    txtCurrentTime.text = formatTime(progress.toLong())
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) { isUserSeeking = true }
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isUserSeeking = false
                controller?.seekTo(seekBar?.progress?.toLong() ?: 0L)
            }
        })
    }

    private fun showCustomPopup(message: String) {
        customPopup?.dismiss() 

        val inflater = getSystemService(Context.LAYOUT_INFLATER_SERVICE) as LayoutInflater
        val layout = inflater.inflate(R.layout.toast_layout, null)
        layout.findViewById<TextView>(R.id.tvToastMessage).text = message

        customPopup = PopupWindow(
            layout,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            false
        )
        customPopup?.elevation = 10f
        customPopup?.showAtLocation(rootLayout, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL, 0, 250)

        Handler(Looper.getMainLooper()).postDelayed({ 
            customPopup?.dismiss() 
        }, 1500)
    }

    private fun updateShuffleRepeatUI(isShuffleOn: Boolean, repeatMode: Int) {
        val grayColor = Color.parseColor("#9E9E9E")
        val purpleColor = Color.parseColor("#7C3AED")

        btnShuffle.imageTintList = ColorStateList.valueOf(if (isShuffleOn) purpleColor else grayColor)

        when (repeatMode) {
            Player.REPEAT_MODE_OFF -> {
                btnRepeat.setImageResource(R.drawable.ic_repeat)
                btnRepeat.imageTintList = ColorStateList.valueOf(grayColor)
            }
            Player.REPEAT_MODE_ALL -> {
                btnRepeat.setImageResource(R.drawable.ic_repeat)
                btnRepeat.imageTintList = ColorStateList.valueOf(purpleColor)
            }
            Player.REPEAT_MODE_ONE -> {
                btnRepeat.setImageResource(R.drawable.ic_repeat_one)
                btnRepeat.imageTintList = ColorStateList.valueOf(purpleColor)
            }
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            updatePlayPauseIcon(isPlaying)
        }
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            updateUI()
            startSeekBarUpdater()
        }
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_READY) {
                // Chỉ cập nhật thời lượng (nhẹ), không giải mã lại ảnh bìa
                updateDurationUI()
                updatePlayPauseIcon(controller?.isPlaying ?: false)
                startSeekBarUpdater()
            }
        }
        override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
            updateShuffleRepeatUI(shuffleModeEnabled, controller?.repeatMode ?: Player.REPEAT_MODE_OFF)
        }

        override fun onRepeatModeChanged(repeatMode: Int) {
            updateShuffleRepeatUI(controller?.shuffleModeEnabled ?: false, repeatMode)
        }
    }

    private fun updateUI() {
        val c = controller ?: return
        val mediaItem = c.currentMediaItem ?: return
        val metadata = mediaItem.mediaMetadata

        txtSongTitle.text = metadata.title ?: "Unknown Title"
        txtArtist.text = metadata.artist ?: "Unknown Artist"

        // Chỉ đổi ảnh bìa khi thật sự sang bài khác
        val uri = getCurrentTrackUri()
        if (uri != lastArtUri) {
            lastArtUri = uri
            showArtwork(uri, metadata.artworkData)
        }

        updateDurationUI()
        updatePlayPauseIcon(c.isPlaying)
        updateFavoriteUI()
    }

    private fun updateDurationUI() {
        val c = controller ?: return
        val duration = c.duration
        if (duration > 0) {
            txtTotalTime.text = formatTime(duration)
            seekBar.max = duration.toInt()
        }
    }

    // Ảnh bìa: có trong cache thì gắn ngay; chưa có thì giải mã + cắt viền đen ở luồng nền
    private fun showArtwork(uri: String?, data: ByteArray?) {
        if (uri == null || data == null || data.contentEquals(defaultArtworkBytes)) {
            imgAlbumArt.setImageResource(R.drawable.bg_cover_default)
            return
        }
        val cached = artCache.get(uri)
        if (cached != null) {
            imgAlbumArt.setImageBitmap(cached)
            return
        }
        artExecutor.execute {
            val bmp: Bitmap? = try {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
                var sample = 1
                val shortSide = minOf(bounds.outWidth, bounds.outHeight)
                while (shortSide / (sample * 2) >= ART_TARGET_PX) sample *= 2
                val decoded = BitmapFactory.decodeByteArray(
                    data, 0, data.size, BitmapFactory.Options().apply { inSampleSize = sample }
                )
                if (decoded != null) BitmapUtils.trimBlackBars(decoded) else null
            } catch (e: Exception) {
                null
            }
            runOnUiThread {
                // Có thể đã chuyển sang bài khác trong lúc giải mã: bỏ kết quả cũ
                if (isDestroyed || lastArtUri != uri) return@runOnUiThread
                if (bmp != null) {
                    artCache.put(uri, bmp)
                    imgAlbumArt.setImageBitmap(bmp)
                } else {
                    imgAlbumArt.setImageResource(R.drawable.bg_cover_default)
                }
            }
        }
    }

    private fun updatePlayPauseIcon(isPlaying: Boolean) {
        val spin = coverSpinAnimator
        if (spin != null) {
            if (isPlaying && spin.isPaused && !queueOpen) spin.resume()
            if (!isPlaying && spin.isRunning && !spin.isPaused) spin.pause()
        }
        val glow = playGlowAnimator
        if (glow != null) {
            if (isPlaying && glow.isPaused && !queueOpen) glow.resume()
            if (!isPlaying && glow.isRunning && !glow.isPaused) {
                glow.pause()
            }
        }
        if (isPlaying) {
            btnPlayPause.setImageResource(R.drawable.ic_np_pause)
        } else {
            btnPlayPause.setImageResource(R.drawable.ic_np_play)
        }
    }

    private fun getCurrentTrackUri(): String? {
        return controller?.currentMediaItem?.localConfiguration?.uri?.toString()
    }

    private fun updateFavoriteUI() {
        val currentUri = getCurrentTrackUri() ?: return
        val prefs = getSharedPreferences("MusicAppPrefs", Context.MODE_PRIVATE)
        val jsonString = prefs.getString("saved_tracks", null) ?: return
        var isFav = false

        try {
            val jsonArray = JSONArray(jsonString)
            for (i in 0 until jsonArray.length()) {
                val obj = jsonArray.getJSONObject(i)
                if (obj.getString("uri") == currentUri) {
                    isFav = obj.optBoolean("isFavorite", false)
                    break
                }
            }
        } catch (e: Exception) { e.printStackTrace() }

        if (isFav) {
            btnFavoriteTop.setImageResource(R.drawable.ic_heart_filled)
            btnFavoriteTop.setColorFilter(Color.parseColor("#FF3B5C"))
            
            btnFavoriteBottom.setText("Đã thích")
            btnFavoriteBottom.setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_heart_filled, 0, 0, 0)
            btnFavoriteBottom.compoundDrawableTintList = ColorStateList.valueOf(Color.parseColor("#FF3B5C"))
            btnFavoriteBottom.setTextColor(Color.parseColor("#FF3B5C"))
        } else {
            btnFavoriteTop.setImageResource(R.drawable.ic_heart_outline)
            btnFavoriteTop.setColorFilter(Color.parseColor("#B45CFF"))
            
            btnFavoriteBottom.setText("Yêu thích")
            btnFavoriteBottom.setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_heart_outline, 0, 0, 0)
            btnFavoriteBottom.compoundDrawableTintList = ColorStateList.valueOf(Color.parseColor("#B45CFF"))
            btnFavoriteBottom.setTextColor(Color.parseColor("#4A2A7A"))
        }
    }

    private fun toggleFavorite() {
        val currentUri = getCurrentTrackUri() ?: return
        val prefs = getSharedPreferences("MusicAppPrefs", Context.MODE_PRIVATE)
        val jsonString = prefs.getString("saved_tracks", null) ?: return

        try {
            val jsonArray = JSONArray(jsonString)
            for (i in 0 until jsonArray.length()) {
                val obj = jsonArray.getJSONObject(i)
                if (obj.getString("uri") == currentUri) {
                    val currentFav = obj.optBoolean("isFavorite", false)
                    obj.put("isFavorite", !currentFav)
                    break
                }
            }
            prefs.edit().putString("saved_tracks", jsonArray.toString()).apply()
            updateFavoriteUI()
        } catch (e: Exception) { e.printStackTrace() }
    }

    private val seekBarUpdater = object : Runnable {
        override fun run() {
            val c = controller
            if (c != null && c.isConnected && c.isPlaying && !isUserSeeking) {
                val currentPos = c.currentPosition
                seekBar.progress = currentPos.toInt()
                txtCurrentTime.text = formatTime(currentPos)
            }
            handler.postDelayed(this, 1000)
        }
    }

    private fun startSeekBarUpdater() {
        handler.removeCallbacks(seekBarUpdater)
        handler.post(seekBarUpdater)
    }

    // ===================== MENU DẤU 3 CHẤM =====================

    // Dựng bảng menu bằng code (thẻ trắng bo góc) và hiện ngay dưới nút 3 chấm
    private fun showMenu(anchor: View, title: String?, rows: List<MenuRow>) {
        menuPopup?.dismiss()
        val dp = resources.displayMetrics.density
        val normalTint = Color.parseColor("#4B4760")

        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((8 * dp).toInt(), (8 * dp).toInt(), (8 * dp).toInt(), (8 * dp).toInt())
        }
        if (title != null) {
            list.addView(TextView(this).apply {
                text = title
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(Color.parseColor("#8E8AA0"))
                setPadding((12 * dp).toInt(), (8 * dp).toInt(), (12 * dp).toInt(), (4 * dp).toInt())
            })
        }
        val bgAttr = TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackground, bgAttr, true)

        for (row in rows) {
            val line = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding((12 * dp).toInt(), (12 * dp).toInt(), (12 * dp).toInt(), (12 * dp).toInt())
                setBackgroundResource(bgAttr.resourceId)
            }
            if (row.iconRes != 0) {
                line.addView(ImageView(this).apply {
                    setImageResource(row.iconRes)
                    imageTintList = ColorStateList.valueOf(if (row.color == Color.parseColor("#1F1B2E")) normalTint else row.color)
                }, LinearLayout.LayoutParams((22 * dp).toInt(), (22 * dp).toInt()))
            }
            line.addView(TextView(this).apply {
                text = row.text
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTextColor(row.color)
            }, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { if (row.iconRes != 0) marginStart = (12 * dp).toInt() })
            line.setOnClickListener {
                menuPopup?.dismiss()
                row.onClick()
            }
            list.addView(line)
        }

        val card = CardView(this).apply {
            radius = 20 * dp
            cardElevation = 12 * dp
            setCardBackgroundColor(Color.WHITE)
            addView(list)
        }
        val popup = PopupWindow(card, (236 * dp).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT, true)
        popup.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        popup.elevation = 15f
        menuPopup = popup
        popup.showAsDropDown(anchor, anchor.width - (236 * dp).toInt(), 0)
    }

    private fun showMoreMenu(anchor: View) {
        val c = controller ?: return
        val red = Color.parseColor("#FF0000")
        val rows = mutableListOf(
            MenuRow("Hẹn giờ tắt nhạc", R.drawable.ic_q_timer) { showSleepTimerMenu(anchor) },
            MenuRow("Tốc độ phát", R.drawable.ic_np_speed) { showSpeedMenu(anchor) },
            MenuRow("Xem hàng đợi", R.drawable.ic_playlist) { openQueue() },
            MenuRow("Tua nhanh 30 giây", R.drawable.ic_np_forward) { skipForward() },
            MenuRow("Chia sẻ bài hát", R.drawable.ic_q_share) { shareCurrentSong() },
            MenuRow("Đặt làm nhạc chuông", R.drawable.ic_np_ringtone) { setAsRingtone() }
        )
        // Chỉ còn 1 bài thì không có gì để xóa
        if (c.mediaItemCount > 1) {
            rows.add(MenuRow("Xóa khỏi hàng đợi", R.drawable.ic_delete, red) { removeCurrentFromQueue() })
        }
        showMenu(anchor, null, rows)
    }

    // ----- Tốc độ phát -----
    private fun showSpeedMenu(anchor: View) {
        val c = controller ?: return
        val current = c.playbackParameters.speed
        val purple = Color.parseColor("#7C3AED")
        val speeds = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)
        val rows = speeds.map { s ->
            val label = (if (s == 1f) "1x (Bình thường)" else "${s}x").replace(".0x", "x")
            val selected = kotlin.math.abs(s - current) < 0.01f
            MenuRow(if (selected) "✓  $label" else label, 0, if (selected) purple else Color.parseColor("#1F1B2E")) {
                c.setPlaybackSpeed(s)
                showCustomPopup("Tốc độ phát: ${if (s == 1f) "bình thường" else "${s}x"}")
            }
        }
        showMenu(anchor, "Tốc độ phát", rows)
    }

    // ----- Hẹn giờ tắt nhạc (bộ đếm chạy trong PlaybackService) -----
    private fun showSleepTimerMenu(anchor: View) {
        val prefs = getSharedPreferences("MusicAppPrefs", Context.MODE_PRIVATE)
        val deadline = prefs.getLong("sleep_deadline", 0L)
        val remainMs = deadline - System.currentTimeMillis()
        val active = deadline == -1L || (deadline > 0L && remainMs > 0L)
        val title = when {
            deadline == -1L -> "Hẹn giờ: dừng khi hết bài"
            active -> "Hẹn giờ: còn ${(remainMs + 59_999L) / 60_000L} phút"
            else -> "Hẹn giờ tắt nhạc"
        }
        val rows = mutableListOf(
            MenuRow("15 phút", R.drawable.ic_q_timer) { setSleepTimer(15) },
            MenuRow("30 phút", R.drawable.ic_q_timer) { setSleepTimer(30) },
            MenuRow("45 phút", R.drawable.ic_q_timer) { setSleepTimer(45) },
            MenuRow("1 giờ", R.drawable.ic_q_timer) { setSleepTimer(60) },
            MenuRow("Hết bài này", R.drawable.ic_q_timer) { setSleepTimer(-1) }
        )
        if (active) rows.add(MenuRow("Tắt hẹn giờ", R.drawable.ic_delete, Color.parseColor("#FF0000")) { setSleepTimer(0) })
        showMenu(anchor, title, rows)
    }

    // minutes: >0 = sau N phút, -1 = hết bài này, 0 = tắt hẹn giờ
    private fun setSleepTimer(minutes: Int) {
        val c = controller ?: return
        c.sendCustomCommand(SessionCommand("SLEEP_TIMER", Bundle.EMPTY), Bundle().apply { putInt("minutes", minutes) })
        showCustomPopup(
            when {
                minutes > 0 -> "Nhạc sẽ tắt sau ${if (minutes == 60) "1 giờ" else "$minutes phút"}"
                minutes == -1 -> "Nhạc sẽ dừng khi hết bài này"
                else -> "Đã tắt hẹn giờ"
            }
        )
    }

    // ----- Tua nhanh 30 giây (không vượt quá cuối bài) -----
    private fun skipForward() {
        val c = controller ?: return
        val duration = c.duration
        var target = c.currentPosition + 30_000L
        if (duration > 0) target = minOf(target, duration - 1000L)
        c.seekTo(maxOf(target, 0L))
        showCustomPopup("Đã tua 30 giây")
    }

    // ----- Chia sẻ file nhạc -----
    private fun shareCurrentSong() {
        val item = controller?.currentMediaItem ?: return
        val title = item.mediaMetadata.title?.toString()?.takeIf { it.isNotBlank() } ?: "Bài hát"
        ShareHelper.shareSong(this, item.localConfiguration?.uri, title)
    }

    // ----- Xóa bài đang phát khỏi hàng đợi (nhạc tự sang bài kế tiếp) -----
    private fun removeCurrentFromQueue() {
        val c = controller ?: return
        if (c.mediaItemCount <= 1) {
            showCustomPopup("Hàng đợi chỉ còn 1 bài")
            return
        }
        c.removeMediaItem(c.currentMediaItemIndex)
        showCustomPopup("Đã xóa khỏi hàng đợi")
    }

    // ----- Đặt làm nhạc chuông: sao chép file vào thư mục Ringtones rồi đặt mặc định -----
    private fun setAsRingtone() {
        val item = controller?.currentMediaItem ?: return
        val uri = item.localConfiguration?.uri ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            showCustomPopup("Cần Android 10 trở lên")
            return
        }
        // Chưa có quyền sửa cài đặt hệ thống: mở trang cấp quyền, cấp xong quay lại bấm lần nữa
        if (!Settings.System.canWrite(this)) {
            showCustomPopup("Hãy cấp quyền rồi thử lại")
            startActivity(
                Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS).apply { data = Uri.parse("package:$packageName") }
            )
            return
        }
        val title = item.mediaMetadata.title?.toString()?.takeIf { it.isNotBlank() } ?: "Nhạc chuông"
        Thread {
            try {
                var name: String? = null
                contentResolver.query(uri, null, null, null, null)?.use { cur ->
                    if (cur.moveToFirst()) {
                        val n = cur.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (n >= 0) name = cur.getString(n)
                    }
                }
                val mime = contentResolver.getType(uri) ?: "audio/mpeg"
                val values = ContentValues().apply {
                    put(MediaStore.Audio.Media.DISPLAY_NAME, name ?: "$title.mp3")
                    put(MediaStore.Audio.Media.TITLE, title)
                    put(MediaStore.Audio.Media.MIME_TYPE, mime)
                    put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_RINGTONES)
                    put(MediaStore.Audio.Media.IS_RINGTONE, 1)
                    put(MediaStore.Audio.Media.IS_PENDING, 1)
                }
                val newUri = contentResolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
                    ?: throw Exception("insert lỗi")
                val input = contentResolver.openInputStream(uri) ?: throw Exception("không đọc được file")
                val output = contentResolver.openOutputStream(newUri) ?: throw Exception("không ghi được file")
                input.use { i -> output.use { o -> i.copyTo(o) } }
                values.clear()
                values.put(MediaStore.Audio.Media.IS_PENDING, 0)
                contentResolver.update(newUri, values, null, null)
                RingtoneManager.setActualDefaultRingtoneUri(this, RingtoneManager.TYPE_RINGTONE, newUri)
                runOnUiThread { if (!isDestroyed) showCustomPopup("Đã đặt làm nhạc chuông") }
            } catch (e: Exception) {
                e.printStackTrace()
                runOnUiThread { if (!isDestroyed) showCustomPopup("Không đặt được nhạc chuông") }
            }
        }.start()
    }

    private fun formatTime(millis: Long): String = TimeUtils.format(millis)

    override fun onDestroy() {
        artExecutor.shutdown()
        effectAnimators.forEach { it.cancel() }
        effectAnimators.clear()
        handler.removeCallbacks(seekBarUpdater)
        customPopup?.dismiss()
        menuPopup?.dismiss()
        controller?.removeListener(playerListener)
        if (::controllerFuture.isInitialized) {
            controllerFuture.addListener({
                MediaController.releaseFuture(controllerFuture)
            }, MoreExecutors.directExecutor())
        }
        super.onDestroy()
    }
}