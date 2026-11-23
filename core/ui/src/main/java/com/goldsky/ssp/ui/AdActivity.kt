package com.goldsky.ssp.ui

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import android.widget.VideoView
import androidx.core.content.FileProvider
import com.goldsky.ssp.core.ui.R
import com.goldsky.ssp.model.AdMedia
import com.goldsky.ssp.model.TargetedAd
import com.goldsky.ssp.payment.AdManager
import com.goldsky.ssp.payment.AdTargetingEvaluator
import com.goldsky.ssp.payment.AnalyticsManager
import com.goldsky.ssp.payment.DeviceRepository
import com.goldsky.ssp.payment.hardware.HardwareFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import java.io.File

class AdActivity : BaseAdActivity() {

    private lateinit var videoAd: VideoView
    private lateinit var imgAd: ImageView
    private lateinit var imgAdFit: ImageView
    // Dims the blurred backdrop so the poster itself stands out.
    private val BACKDROP_DIM = android.graphics.Color.argb(110, 0, 0, 0)
    private lateinit var announcementCard: SignboardView
    private lateinit var textAdCard: SignboardView
    private lateinit var tvPrompt: TextView
    private lateinit var btnPause: ImageView

    private var fullPlaylist: List<TargetedAd> = emptyList()
    private var currentIndex = 0

    private var currentAdId: String? = null
    private var adStartTime: Long = 0
    private var wasInterrupted = false

    private var preloadedUri: Uri? = null
    private var preloadedType: String? = null

    private val advanceHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var pendingAdvance: Runnable? = null
    private var isPaused = false
    private var playlistJob: kotlinx.coroutines.Job? = null
    private var promptAnimator: ObjectAnimator? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_ad)

        videoAd = findViewById(R.id.video_ad)
        imgAd = findViewById(R.id.img_ad)
        imgAdFit = findViewById(R.id.img_ad_fit)
        announcementCard = findViewById<SignboardView>(R.id.layout_announcement).apply { style = SignboardView.Style.NOTICE }
        textAdCard = findViewById<SignboardView>(R.id.layout_text_ad).apply { style = SignboardView.Style.BILLBOARD }
        tvPrompt = findViewById(R.id.tv_ad_prompt)
        btnPause = findViewById(R.id.btn_pause_ad)

        // A display nobody pays on (Aegis Vend Screen): no "tap to pay" call to action.
        if (intent.getBooleanExtra(EXTRA_NO_PROMPT, false)) tvPrompt.visibility = View.GONE
        else setupPromptAnimation()
        loadPlaylist()
        startPlayback()

        findViewById<View>(R.id.ad_bg_tap_handler).setOnClickListener {
            wasInterrupted = true
            reportAdCompletion()
            finish()
        }

        btnPause.setOnClickListener { togglePauseResume() }

        // Cancelled in onDestroy: the flow never completes, so a collector on a scope of its own
        // kept every closed ad screen alive -- 253 froze after 22 days / 406 ad screens (2026-11-22).
        playlistJob = AdManager.playlistUpdateFlow.onEach { newAds ->
            val wasEmpty = fullPlaylist.isEmpty()
            fullPlaylist = newAds
            // Opened with nothing to play, the placeholder stayed for good: two videos added
            // in Cael never showed until the screen was left (255 Flex, 2026-11-10).
            if (wasEmpty && newAds.isNotEmpty() && !isFinishing) {
                advanceHandler.removeCallbacksAndMessages(null)
                playNext()
            }
        }.launchIn(CoroutineScope(Dispatchers.Main))
    }

    private fun loadPlaylist() {
        fullPlaylist = AdManager.getCachedPlaylist(this)
    }

    private fun startPlayback() {
        if (fullPlaylist.isEmpty()) {
            showImageFallback()
            return
        }
        playNext()
    }

    private fun playNext() {
        if (fullPlaylist.isEmpty()) {
            showImageFallback()
            return
        }
        reportAdCompletion()
        val activeAds = fullPlaylist.filter { AdTargetingEvaluator.isAdActive(it.entry) }
        if (activeAds.isEmpty()) {
            showImageFallback()
            advanceHandler.postDelayed({ if (!isFinishing) playNext() }, 30000)
            return
        }
        val sortedAds = activeAds.sortedWith(
            compareByDescending<TargetedAd> { AdTargetingEvaluator.getPriority(it.entry) }
            .thenBy { it.entry.play_order }
        )
        val adIndex = if (currentIndex >= sortedAds.size) 0 else currentIndex
        val targeted = sortedAds[adIndex]
        val ad = targeted.media
        currentIndex = (adIndex + 1) % sortedAds.size
        currentAdId = ad.id
        adStartTime = System.currentTimeMillis()
        wasInterrupted = false
        if (ad.media_type == "TEXT" || ad.media_type == "TEXT_AD") {
            val text = ad.text_content
            if (text.isNullOrBlank()) {
                playNext()
                return
            }
            if (ad.media_type == "TEXT_AD") playTextAd(text) else playText(text)
            return
        }
        val mediaUrl = ad.media_url
        if (mediaUrl == null) {
            playNext()
            return
        }
        val adsDir = AdManager.getAdsDir(this)
        val file = File(adsDir, ad.id + getExtension(mediaUrl))
        if (!file.exists()) {
            if (currentIndex == 0) {
                showImageFallback()
                advanceHandler.postDelayed({ if (!isFinishing) playNext() }, 30000)
                return
            }
            playNext()
            return
        }
        if (ad.media_type == "VIDEO") playVideo(file) else playImage(file)
        preloadNext(sortedAds, (adIndex + 1) % sortedAds.size)
    }

    private fun preloadNext(playlist: List<TargetedAd>, nextIndex: Int) {
        if (playlist.isEmpty()) return
        val nextAd = playlist[nextIndex]
        val media = nextAd.media
        if (media.media_type == "TEXT" || media.media_type == "TEXT_AD") {
            preloadedUri = null
            preloadedType = media.media_type
            return
        }
        val mediaUrl = media.media_url ?: return
        val file = File(AdManager.getAdsDir(this), media.id + getExtension(mediaUrl))
        if (file.exists()) {
            preloadedUri = adUri(file)
            preloadedType = media.media_type
        }
    }

    // An app shell without the FileProvider declared crashed here on every video ad (255 Flex,
    // 2026-11-10): play the file straight from our own storage instead.
    private fun adUri(file: File): android.net.Uri = try {
        FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
    } catch (e: IllegalArgumentException) {
        android.util.Log.w("AdActivity", "No FileProvider in this app, playing the file directly: ${e.message}")
        android.net.Uri.fromFile(file)
    }

    private fun playVideo(file: File) {
        resetPauseState()
        imgAd.visibility = View.GONE
        imgAdFit.visibility = View.GONE
        announcementCard.visibility = View.GONE
        textAdCard.visibility = View.GONE
        videoAd.visibility = View.VISIBLE
        btnPause.visibility = View.VISIBLE
        val contentUri = if (preloadedType == "VIDEO" && preloadedUri != null) preloadedUri!! else adUri(file)
        videoAd.setVideoURI(contentUri)
        // Full screen: tell the view the video's size so it can cover the screen.
        videoAd.setOnPreparedListener { mp -> (videoAd as? FillVideoView)?.setVideoSize(mp.videoWidth, mp.videoHeight) }
        videoAd.setOnCompletionListener { playNext() }
        videoAd.setOnErrorListener { _, _, _ -> playNext(); true }
        videoAd.start()
    }

    private fun playImage(file: File) {
        resetPauseState()
        videoAd.visibility = View.GONE
        announcementCard.visibility = View.GONE
        textAdCard.visibility = View.GONE
        imgAd.visibility = View.VISIBLE
        btnPause.visibility = View.VISIBLE
        val bitmap = decodeForScreen(file)
        if (bitmap == null) {
            playNext()
            return
        }
        imgAd.setImageBitmap(blurredBackdrop(bitmap))
        imgAd.setColorFilter(BACKDROP_DIM)
        imgAdFit.setImageBitmap(bitmap)
        imgAdFit.visibility = View.VISIBLE
        scheduleAdvance(10000L)
    }

    /**
     * Decodes [file] subsampled to about the screen size. setImageURI decoded
     * the full image: a camera-size picture is ~48 MB of pixels on a 480x480
     * screen and can exceed the bitmap draw limit or the app's memory.
     */
    private fun decodeForScreen(file: File): android.graphics.Bitmap? = runCatching {
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
        val dm = resources.displayMetrics
        val target = maxOf(dm.widthPixels, dm.heightPixels)
        var sample = 1
        while (minOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= target) sample *= 2
        android.graphics.BitmapFactory.decodeFile(file.path, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })
    }.getOrNull()

    /**
     * A strong blur without RenderEffect (API 31+; the floor is 25): shrink
     * to a few dozen pixels with filtering, then let centerCrop scale it up.
     */
    private fun blurredBackdrop(src: android.graphics.Bitmap): android.graphics.Bitmap {
        val w = 24
        val h = maxOf(1, Math.round(w * src.height / src.width.toFloat()))
        val tiny = android.graphics.Bitmap.createScaledBitmap(src, w, h, true)
        return android.graphics.Bitmap.createScaledBitmap(tiny, w * 8, h * 8, true)
    }

    private fun playText(text: String) {
        resetPauseState()
        videoAd.visibility = View.GONE
        imgAd.visibility = View.GONE
        imgAdFit.visibility = View.GONE
        textAdCard.visibility = View.GONE
        announcementCard.visibility = View.VISIBLE
        btnPause.visibility = View.VISIBLE
        announcementCard.text = text
        scheduleAdvance(8000L)
    }

    private fun playTextAd(text: String) {
        resetPauseState()
        videoAd.visibility = View.GONE
        imgAd.visibility = View.GONE
        imgAdFit.visibility = View.GONE
        announcementCard.visibility = View.GONE
        textAdCard.visibility = View.VISIBLE
        btnPause.visibility = View.VISIBLE
        textAdCard.text = text
        scheduleAdvance(8000L)
    }

    private fun scheduleAdvance(delayMs: Long) {
        pendingAdvance?.let { advanceHandler.removeCallbacks(it) }
        val runnable = Runnable { if (!isFinishing) playNext() }
        pendingAdvance = runnable
        advanceHandler.postDelayed(runnable, delayMs)
    }

    private fun reportAdCompletion() {
        val adId = currentAdId ?: return
        val duration = System.currentTimeMillis() - adStartTime
        if (duration < 500) return
        val sn = DeviceRepository.getPersistedDeviceSn() ?: "UNKNOWN"
        AnalyticsManager.recordPlayback(sn, adId, adStartTime, duration, wasInterrupted)
        currentAdId = null
    }

    private val autoResume = Runnable { if (isPaused && !isFinishing) togglePauseResume() }

    private fun resetPauseState() {
        advanceHandler.removeCallbacks(autoResume)
        isPaused = false
        btnPause.setImageResource(R.drawable.ic_pause)
    }

    private fun togglePauseResume() {
        isPaused = !isPaused
        if (isPaused) {
            if (videoAd.visibility == View.VISIBLE && videoAd.isPlaying) videoAd.pause()
            pendingAdvance?.let { advanceHandler.removeCallbacks(it) }
            btnPause.setImageResource(R.drawable.ic_play)
            // Never paused for good: 255 sat on one paused ad 19:00 -> 00:37 (2026-11-22), no
            // rotation and no ad logs. Resume on its own after 60 s.
            advanceHandler.postDelayed(autoResume, 60_000L)
        } else {
            advanceHandler.removeCallbacks(autoResume)
            when {
                videoAd.visibility == View.VISIBLE -> videoAd.start()
                imgAd.visibility == View.VISIBLE -> scheduleAdvance(10000L)
                announcementCard.visibility == View.VISIBLE -> scheduleAdvance(8000L)
                textAdCard.visibility == View.VISIBLE -> scheduleAdvance(8000L)
            }
            btnPause.setImageResource(R.drawable.ic_pause)
        }
    }

    private fun getExtension(url: String): String = if (url.contains(".mp4")) ".mp4" else if (url.contains(".jpg")) ".jpg" else ".png"

    private fun setupPromptAnimation() {
        // 1.0 <-> 0.6, not down to 0.2: the pill is the screen's call to
        // action and nearly vanished over bright video at the low end.
        // Infinite: it keeps running after the screen closes unless cancelled in onDestroy.
        promptAnimator = ObjectAnimator.ofFloat(tvPrompt, View.ALPHA, 1.0f, 0.6f).apply {
            duration = 1000
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            start()
        }
    }

    private fun showImageFallback() {
        videoAd.visibility = View.GONE
        announcementCard.visibility = View.GONE
        textAdCard.visibility = View.GONE
        imgAd.visibility = View.VISIBLE
        imgAdFit.visibility = View.GONE
        imgAd.clearColorFilter()
        imgAd.setImageResource(R.drawable.ad_placeholder)
        btnPause.visibility = View.GONE
    }

    override fun onResume() {
        super.onResume()
        stopAdTimer()
        // Only where those vendors are registered: a display with no scanner (Aegis Vend
        // Screen) has none, and the lookup throws.
        runCatching { HardwareFactory.getScannerProvider(this, "IDTECH").setScannerLed(false) }
        runCatching { HardwareFactory.getScannerProvider(this, "PAX").setScannerLed(false) }
        if (!isPaused && videoAd.visibility == View.VISIBLE && !videoAd.isPlaying) videoAd.start()
    }

    override fun onPause() {
        super.onPause()
        reportAdCompletion()
        if (videoAd.isPlaying) videoAd.pause()
    }

    override fun onDestroy() {
        playlistJob?.cancel()
        playlistJob = null
        promptAnimator?.cancel()
        promptAnimator = null
        advanceHandler.removeCallbacksAndMessages(null)
        videoAd.stopPlayback()
        super.onDestroy()
    }

    companion object {
        /** Boolean extra: hide the "tap to pay" prompt. */
        const val EXTRA_NO_PROMPT = "no_prompt"
    }
}
