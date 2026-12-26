package `is`.xyz.mpv

import `is`.xyz.mpv.databinding.PlayerBinding
import `is`.xyz.mpv.databinding.FrameRateHeaderBinding
import `is`.xyz.mpv.MPVLib.MpvEvent
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.annotation.SuppressLint
import android.app.ForegroundServiceStartNotAllowedException
import androidx.appcompat.app.AlertDialog
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.material.color.DynamicColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.drawable.Icon
import android.util.Log
import android.media.AudioManager
import android.net.Uri
import android.os.*
import androidx.preference.PreferenceManager.getDefaultSharedPreferences
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Rational
import androidx.core.content.ContextCompat
import android.view.*
import android.view.ViewGroup.MarginLayoutParams
import android.widget.Button
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.addCallback
import androidx.annotation.DrawableRes
import androidx.annotation.IdRes
import androidx.annotation.LayoutRes
import androidx.annotation.RequiresApi
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.media.AudioAttributesCompat
import androidx.media.AudioFocusRequestCompat
import androidx.media.AudioManagerCompat
import java.lang.IllegalArgumentException
import kotlin.math.roundToInt

typealias StateRestoreCallback = () -> Unit

class MPVActivity : AppCompatActivity(), MPVLib.EventObserver, TouchGesturesObserver {
    // for calls to eventUi() and eventPropertyUi()
    private val eventUiHandler = Handler(Looper.getMainLooper())
    // for use with fadeRunnable1..3
    private val fadeHandler = Handler(Looper.getMainLooper())
    // for use with stopServiceRunnable
    private val stopServiceHandler = Handler(Looper.getMainLooper())

    /**
     * DO NOT USE THIS
     */
    private var activityIsStopped = false

    private var activityIsForeground = true
    private var didResumeBackgroundPlayback = false
    private var userIsOperatingSeekbar = false

    private var toast: Toast? = null

    private var audioManager: AudioManager? = null
    private var audioFocusRequest: AudioFocusRequestCompat? = null
    private var audioFocusRestore: () -> Unit = {}

    private val psc = Utils.PlaybackStateCache()
    private var mediaSession: MediaSessionCompat? = null

    private lateinit var binding: PlayerBinding
    private lateinit var gestures: TouchGestures

    // convenience alias
    private val player get() = binding.player
    private val videoFilters by lazy { VideoFilters(this) }

    private val seekBarChangeListener = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
            if (!fromUser)
                return
            player.timePos = seekTarget(progress.toDouble() / SEEK_BAR_PRECISION,
                psc.duration / 1000.0)
            // Note: don't call updatePlaybackPos() here either
        }

        override fun onStartTrackingTouch(seekBar: SeekBar) {
            userIsOperatingSeekbar = true
        }

        override fun onStopTrackingTouch(seekBar: SeekBar) {
            userIsOperatingSeekbar = false
            showControls() // re-trigger display timeout
        }
    }

    private var becomingNoisyReceiverRegistered = false
    private val becomingNoisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS, "noisy")
            }
        }
    }

    // Fade out controls
    private val fadeRunnable = object : Runnable {
        var hasStarted = false
        private val listener = object : AnimatorListenerAdapter() {
            override fun onAnimationStart(animation: Animator) { hasStarted = true }

            override fun onAnimationCancel(animation: Animator) { hasStarted = false }

            override fun onAnimationEnd(animation: Animator) {
                if (hasStarted)
                    hideControls()
                hasStarted = false
            }
        }

        override fun run() {
            binding.topControls.animate().alpha(0f).setDuration(CONTROLS_FADE_DURATION)
            binding.controls.animate().alpha(0f).setDuration(CONTROLS_FADE_DURATION).setListener(listener)
        }
    }

    // Fade out unlock button
    private val fadeRunnable2 = object : Runnable {
        private val listener = object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                binding.unlockBtn.visibility = View.GONE
            }
        }

        override fun run() {
            binding.unlockBtn.animate().alpha(0f).setDuration(CONTROLS_FADE_DURATION).setListener(listener)
        }
    }

    // Fade out gesture text
    private val fadeRunnable3 = object : Runnable {
        // okay this doesn't actually fade...
        override fun run() {
            binding.gestureTextView.visibility = View.GONE
        }
    }

    private val stopServiceRunnable = Runnable {
        val intent = Intent(this, BackgroundPlaybackService::class.java)
        applicationContext.stopService(intent)
    }

    /* Settings */
    private var statsMode = PlaybackStats.OFF

    private var backgroundPlayMode = ""
    private var noUIPauseMode = ""

    private var shouldSavePosition = true

    private lateinit var portrait: PortraitPanel
    private val portraitMode get() = binding.portraitPanel.root.isVisible
    private val rotatable by lazy { packageManager.hasSystemFeature(PackageManager.FEATURE_SCREEN_PORTRAIT) }
    private val rotation = PlaybackRotation()
    private val applyTilt = Runnable {
        rotation.settle()?.let { landscape ->
            if (!lockedUI && !isInMultiWindowMode && !isInPictureInPictureMode)
                requestAxis(landscape)
        }
    }
    private val tiltListener by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                val sideways = display?.rotation == Surface.ROTATION_90 || display?.rotation == Surface.ROTATION_270
                val wide = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
                if (rotation.sample(orientation, wide != sideways)) {
                    eventUiHandler.removeCallbacks(applyTilt)
                    eventUiHandler.postDelayed(applyTilt, 350)
                }
            }
        }
    }

    private var controlsAtBottom = true
    private var avoidCameraCutout = false
    private var showMediaTitle = false
    private var useTimeRemaining = false

    private var ignoreAudioFocus = false
    private var playlistExitWarning = true

    private var smoothSeekGesture = false
    /* * */

    @SuppressLint("ClickableViewAccessibility")
    private fun initListeners() {
        with (binding) {
            backBtn.setOnClickListener { onBackPressedImpl() }
            rotateBtn.setOnClickListener { cycleOrientation() }
            portraitPanel.audio.setOnClickListener { cycleAudio() }
            portraitPanel.subtitles.setOnClickListener { cycleSub() }
            portraitPanel.decoder.setOnClickListener { pickDecoder() }
            portraitPanel.manage.setOnClickListener { openPlaylistMenu(pauseForDialog()) }
            queueBtn.setOnClickListener { openPlaylistMenu(pauseForDialog()) }
            fpsBtn.setOnClickListener { toggleStats() }
            prevBtn.setOnClickListener { playlistPrev() }
            nextBtn.setOnClickListener { playlistNext() }
            cycleAudioBtn.setOnClickListener { cycleAudio() }
            cycleSubsBtn.setOnClickListener { cycleSub() }
            playBtn.setOnClickListener { player.cyclePause() }
            cycleDecoderBtn.setOnClickListener { pickDecoder() }
            cycleSpeedBtn.setOnClickListener { cycleSpeed() }
            toggleVfiBtn.setOnClickListener { toggleVfi() }
            topLockBtn.setOnClickListener { lockUI() }
            topPiPBtn.setOnClickListener { goIntoPiP() }
            topMenuBtn.setOnClickListener { openTopMenu() }
            unlockBtn.setOnClickListener { unlockUI() }
            playbackDurationTxt.setOnClickListener {
                useTimeRemaining = !useTimeRemaining
                updatePlaybackPos(psc.positionSec)
                updatePlaybackDuration(psc.durationSec)
            }

            cycleAudioBtn.setOnLongClickListener { pickAudio(); true }
            cycleSpeedBtn.setOnLongClickListener { pickSpeed(); true }
            cycleSubsBtn.setOnLongClickListener { pickSub(); true }
            prevBtn.setOnLongClickListener { openPlaylistMenu(pauseForDialog()); true }
            nextBtn.setOnLongClickListener { openPlaylistMenu(pauseForDialog()); true }
            cycleDecoderBtn.setOnLongClickListener { pickDecoder(); true }

            playbackSeekbar.setOnSeekBarChangeListener(seekBarChangeListener)
        }

        player.setOnTouchListener { _, e ->
            if (lockedUI) false else gestures.onTouchEvent(e)
        }

        player.addOnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
            gestures.setMetrics(view.width.toFloat(), view.height.toFloat())
        }
        // Capture XML padding once, so rotations and repeated inset dispatches don't accumulate.
        fun View.paddingInsets() = Insets.of(paddingLeft, paddingTop, paddingRight, paddingBottom)
        val top = binding.topControls.paddingInsets()
        val bottom = binding.controls.paddingInsets()
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val compact = portraitMode
            val bars = if (compact) insets.getInsetsIgnoringVisibility(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            ) else Insets.NONE
            binding.root.setPadding(bars.left, bars.top, bars.right, 0)
            binding.portraitPanel.root.setPadding(0, 0, 0, bars.bottom)
            // Bounds are reported in the current rotation. A left/right camera
            // must not inherit the status bar's top inset in landscape.
            val camera = insets.toWindowInsets()?.displayCutout?.let { cutout ->
                cameraEdgeInsets(
                    safe = insets.getInsets(WindowInsetsCompat.Type.displayCutout()),
                    left = !cutout.boundingRectLeft.isEmpty,
                    top = !cutout.boundingRectTop.isEmpty,
                    right = !cutout.boundingRectRight.isEmpty,
                    bottom = !cutout.boundingRectBottom.isEmpty
                )
            } ?: Insets.NONE
            val safe = playerControlInsets(
                navigation = insets.getInsets(WindowInsetsCompat.Type.navigationBars()),
                tappable = insets.getInsets(WindowInsetsCompat.Type.tappableElement()),
                caption = if (isInMultiWindowMode) insets.getInsets(WindowInsetsCompat.Type.captionBar()) else Insets.NONE,
                cutout = camera,
                avoidCutout = avoidCameraCutout
            )
            // Keep both gradients full bleed. Only the interactive content moves.
            if (compact) {
                val gap = Utils.convertDp(this, 4f)
                binding.topControls.setPadding(gap, 0, gap, gap)
                binding.controls.setPadding(gap, gap, gap, 0)
                binding.cornerOverlays.setPadding(0, 0, 0, 0)
            } else {
                binding.topControls.setPadding(top.left + safe.left, top.top + safe.top,
                    top.right + safe.right, top.bottom)
                binding.controls.setPadding(bottom.left + safe.left, bottom.top,
                    bottom.right + safe.right, maxOf(bottom.bottom, safe.bottom))
                binding.cornerOverlays.setPadding(safe.left, safe.top, safe.right, 0)
            }
            insets
        }

        onBackPressedDispatcher.addCallback(this) {
            onBackPressedImpl()
        }

        addOnPictureInPictureModeChangedListener { info ->
            onPiPModeChangedImpl(info.isInPictureInPictureMode)
        }
        addOnMultiWindowModeChangedListener { info ->
            player.multiWindow = info.isInMultiWindowMode
            updatePlayerLayout(resources.configuration)
        }
    }

    private var playbackHasStarted = false
    private var onloadCommands = mutableListOf<Array<String>>()

    // Activity lifetime

    override fun onCreate(icicle: Bundle?) {
        val dynamic = getDefaultSharedPreferences(this).getBoolean("material_you_theming", true)
        if (dynamic) DynamicColors.applyToActivityIfAvailable(this)
        super.onCreate(icicle)
        if (icicle == null && isTaskRoot) Elite.notifyGpuOnly(this)

        // Do these here and not in MainActivity because mpv can be launched from a file browser
        Utils.copyAssets(this)
        anvilInstalled = Elite.install(this)
        MPVLib.addLogObserver(anvilLog)
        BackgroundPlaybackService.createNotificationChannel(this)

        binding = PlayerBinding.inflate(layoutInflater)
        portrait = PortraitPanel(binding.portraitPanel, player)
        setContentView(binding.root)
        if (dynamic && DynamicColors.isDynamicColorAvailable()) {
            val accent = getColor(android.R.color.system_accent1_200)
            binding.playbackSeekbar.progressTintList = ColorStateList.valueOf(accent)
            binding.playbackSeekbar.thumbTintList = ColorStateList.valueOf(accent)
            binding.toggleVfiBtn.setTextColor(accent)
            binding.playBtn.backgroundTintList = ColorStateList.valueOf(accent)
        }

        // Init controls to be hidden and view fullscreen
        hideControls()

        // Initialize listeners for the player view
        initListeners()
        binding.toggleVfiBtn.isEnabled = false

        gestures = TouchGestures(this)

        // set up initial UI state
        readSettings()
        run {
            // edge-to-edge & immersive mode
            WindowCompat.setDecorFitsSystemWindows(window, false)
            val insetsController = WindowCompat.getInsetsController(window, window.decorView)
            insetsController.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE))
            binding.topPiPBtn.visibility = View.GONE
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN))
            binding.topLockBtn.visibility = View.GONE

        updatePlayerLayout(resources.configuration)
        startOrientation()

        // Parse the intent
        val filepath = parsePathFromIntent(intent)
        if (intent.action == Intent.ACTION_VIEW) {
            parseIntentExtras(intent.extras)
        }

        if (filepath == null) {
            Log.e(TAG, "No file given, exiting")
            showToast(getString(R.string.error_no_file))
            finishWithResult(RESULT_CANCELED)
            return
        }

        vfiDecoder.preferred = if (intent.getByteExtra("decode_mode", 0) == 2.toByte()) "no"
            else player.normalDecoder
        player.addObserver(this)
        player.initialize(filesDir.path, cacheDir.path)
        MPVLib.setPropertyInt("framegen-fast", 0)
        player.playFile(filepath, intent.action == DirectoryQueue.ACTION)

        mediaSession = initMediaSession()
        updateMediaSession()
        BackgroundPlaybackService.mediaToken = mediaSession?.sessionToken

        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val audioSessionId = audioManager!!.generateAudioSessionId()
        if (audioSessionId != AudioManager.ERROR)
            player.setAudioSessionId(audioSessionId)
        else
            Log.w(TAG, "AudioManager.generateAudioSessionId() returned error")

        volumeControlStream = STREAM_TYPE
    }

    private fun finishWithResult(code: Int, includeTimePos: Boolean = false) {
        // Refer to http://mpv-android.github.io/mpv-android/intent.html
        // FIXME: should track end-file events to accurately report OK vs CANCELED
        if (isFinishing) // only count first call
            return
        val result = Intent(RESULT_INTENT)
        result.data = if (intent.data?.scheme == "file") null else intent.data
        if (includeTimePos) {
            result.putExtra("position", psc.position.toInt())
            result.putExtra("duration", psc.duration.toInt())
        }
        setResult(code, result)
        finish()
    }

    override fun onDestroy() {
        Log.v(TAG, "Exiting.")

        gestures.cancel()
        binding.portraitPanel.queue.adapter = null
        fadeHandler.removeCallbacksAndMessages(null)
        // Suppress any further callbacks
        activityIsForeground = false

        BackgroundPlaybackService.mediaToken = null
        mediaSession?.let {
            it.isActive = false
            it.release()
        }
        mediaSession = null

        audioFocusRequest?.let {
            AudioManagerCompat.abandonAudioFocusRequest(audioManager!!, it)
        }
        audioFocusRequest = null

        // take the background service with us
        stopServiceRunnable.run()

        player.removeObserver(this)
        MPVLib.removeLogObserver(anvilLog)
        player.destroy()
        DirectoryQueue.clear()
        remoteFiles.forEach { runCatching { it.close() } }
        remoteFiles.clear()
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent?) {
        Log.v(TAG, "onNewIntent($intent)")
        super.onNewIntent(intent)

        // Happens when mpv is still running (not necessarily playing) and the user selects a new
        // file to be played from another app
        val filepath = intent?.let { parsePathFromIntent(it) }
        if (filepath == null) {
            return
        }

        if (intent.action == DirectoryQueue.ACTION) {
            startOrientation()
            // An explicit directory selection must use playlist-start, even if
            // the old player was kept alive by background playback.
            checkpointDirectory()
            setIntent(intent)
            DirectoryQueue.load(filepath)
            player.paused = false
        } else if (!activityIsForeground && didResumeBackgroundPlayback) {
            MPVLib.command(arrayOf("loadfile", filepath, "append"))
            showToast(getString(R.string.notice_file_appended))
            moveTaskToBack(true)
        } else {
            startOrientation()
            MPVLib.command(arrayOf("loadfile", filepath))
        }
    }

    private fun updateAudioPresence() {
        val haveAudio = MPVLib.getPropertyBoolean("current-tracks/audio/selected")
        if (haveAudio == null) {
            // If we *don't know* if there's an active audio track then don't update to avoid
            // spurious UI changes. The property will become available again later.
            return
        }
        isPlayingAudio = (haveAudio && MPVLib.getPropertyBoolean("mute") != true)
    }

    private fun isPlayingAudioOnly(): Boolean {
        if (!isPlayingAudio)
            return false
        val image = MPVLib.getPropertyString("current-tracks/video/image")
        return image.isNullOrEmpty() || image == "yes"
    }

    private fun shouldBackground(): Boolean {
        if (isFinishing) // about to exit?
            return false
        return when (backgroundPlayMode) {
            "always" -> true
            "audio-only" -> isPlayingAudioOnly()
            else -> false // "never"
        }
    }

    override fun onPause() {
        listenForRotation(false)
        gestures.cancel()
        checkpointDirectory()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            if (isInMultiWindowMode || isInPictureInPictureMode) {
                Log.v(TAG, "Going into multi-window mode")
                super.onPause()
                return
            }
        }

        onPauseImpl()
    }

    private fun tryStartForegroundService(intent: Intent): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                ContextCompat.startForegroundService(this, intent)
            } catch (e: ForegroundServiceStartNotAllowedException) {
                Log.w(TAG, e)
                return false
            }
        } else {
            ContextCompat.startForegroundService(this, intent)
        }
        return true
    }

    private fun onPauseImpl() {
        val fmt = MPVLib.getPropertyString("video-format")
        val shouldBackground = shouldBackground()
        if (shouldBackground && !fmt.isNullOrEmpty())
            BackgroundPlaybackService.thumbnail = MPVLib.grabThumbnail(THUMB_SIZE)
        else
            BackgroundPlaybackService.thumbnail = null
        // media session uses the same thumbnail
        updateMediaSession()

        activityIsForeground = false
        eventUiHandler.removeCallbacksAndMessages(null)
        if (isFinishing) {
            savePosition()
            // tell mpv to shut down so that any other property changes or such are ignored,
            // preventing useless busywork
            MPVLib.command(arrayOf("stop"))
        } else if (!shouldBackground) {
            player.paused = true
        }
        writeSettings()
        super.onPause()

        didResumeBackgroundPlayback = shouldBackground
        if (shouldBackground) {
            Log.v(TAG, "Resuming playback in background")
            stopServiceHandler.removeCallbacks(stopServiceRunnable)
            val serviceIntent = Intent(this, BackgroundPlaybackService::class.java)
            if (!tryStartForegroundService(serviceIntent)) {
                didResumeBackgroundPlayback = false
                player.paused = true
            }
        }
    }

    private fun readSettings() {
        // FIXME: settings should be in their own class completely
        val prefs = getDefaultSharedPreferences(applicationContext)
        val getString: (String, Int) -> String = { key, defaultRes ->
            prefs.getString(key, resources.getString(defaultRes))!!
        }

        gestures.syncSettings(prefs, resources)
        player.preferPeakRefresh = prefs.getBoolean(PlaybackRefresh.PREFER_PEAK, false)

        statsMode = PlaybackStats.from(prefs.getString("stats_mode", ""))
        this.backgroundPlayMode = getString("background_play", R.string.pref_background_play_default)
        this.noUIPauseMode = getString("no_ui_pause", R.string.pref_no_ui_pause_default)
        this.shouldSavePosition = prefs.getBoolean("save_position", true)
        this.controlsAtBottom = prefs.getBoolean("bottom_controls", true)
        this.showMediaTitle = prefs.getBoolean("display_media_title", true)
        this.useTimeRemaining = prefs.getBoolean("use_time_remaining", false)
        this.ignoreAudioFocus = prefs.getBoolean("ignore_audio_focus", false)
        this.playlistExitWarning = prefs.getBoolean("playlist_exit_warning", true)
        this.smoothSeekGesture = prefs.getBoolean("seek_gesture_smooth", false)
    }

    private fun writeSettings() {
        val prefs = getDefaultSharedPreferences(applicationContext)

        with (prefs.edit()) {
            putBoolean("use_time_remaining", useTimeRemaining)
            commit()
        }
    }

    override fun onStart() {
        super.onStart()
        activityIsStopped = false
        player.multiWindow = isInMultiWindowMode
        player.playbackPaused = psc.pause
        player.watchDisplay(window)
        restartStats()
    }

    override fun onStop() {
        checkpointDirectory()
        super.onStop()
        activityIsStopped = true
        player.watchDisplay(null)
        fadeHandler.removeCallbacks(statsTick)
    }

    override fun onResume() {
        listenForRotation(true)
        avoidCameraCutout = getDefaultSharedPreferences(this).getBoolean("avoid_camera_cutout", false)
        ViewCompat.requestApplyInsets(binding.root)
        // If we weren't actually in the background (e.g. multi window mode), don't reinitialize stuff
        if (activityIsForeground) {
            super.onResume()
            return
        }

        if (lockedUI) { // precaution
            Log.w(TAG, "resumed with locked UI, unlocking")
            unlockUI()
        }

        // Init controls to be hidden and view fullscreen
        hideControls()
        readSettings()
        updatePlayerLayout(resources.configuration)
        restartStats()

        activityIsForeground = true
        if (playbackHasStarted) {
            if (pendingFileReset) resetFileState()
            updateVfi()
        }
        // stop background service with a delay
        stopServiceHandler.removeCallbacks(stopServiceRunnable)
        stopServiceHandler.postDelayed(stopServiceRunnable, 1000L)

        refreshUi()

        super.onResume()
    }

    private fun savePosition() {
        if (!shouldSavePosition) return
        val path = MPVLib.getPropertyString("path") ?: return
        // Both kinds of handle expire when the playback session ends.
        if (path.startsWith("fd://") || path.startsWith("fgvideo://")) return
        if (MPVLib.getPropertyBoolean("eof-reached") ?: true) {
            Log.d(TAG, "player indicates EOF, not saving watch-later config")
            return
        }
        MPVLib.command(arrayOf("write-watch-later-config"))
    }

    /**
     * Requests or abandons audio focus and noisy receiver depending on the playback state.
     * @warning Call from event thread, not UI thread
     */
    private fun handleAudioFocus() {
        if ((psc.pause && !psc.cachePause) || !isPlayingAudio) {
            if (becomingNoisyReceiverRegistered)
                unregisterReceiver(becomingNoisyReceiver)
            becomingNoisyReceiverRegistered = false
            // TODO: could abandon audio focus after a timeout
        } else {
            if (!becomingNoisyReceiverRegistered)
                registerReceiver(
                    becomingNoisyReceiver,
                    IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
                )
            becomingNoisyReceiverRegistered = true
            // (re-)request audio focus
            // Note that this will actually request focus every time the user unpauses, refer to discussion in #1066
            if (requestAudioFocus()) {
                onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN, "request")
            } else {
                onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS, "request")
            }
        }
    }

    private fun requestAudioFocus(): Boolean {
        val manager = audioManager ?: return false
        val req = audioFocusRequest ?:
            with(AudioFocusRequestCompat.Builder(AudioManagerCompat.AUDIOFOCUS_GAIN)) {
            setAudioAttributes(with(AudioAttributesCompat.Builder()) {
                // N.B.: libmpv may use different values in ao_audiotrack, but here we always pretend to be music.
                setUsage(AudioAttributesCompat.USAGE_MEDIA)
                setContentType(AudioAttributesCompat.CONTENT_TYPE_MUSIC)
                build()
            })
            setOnAudioFocusChangeListener {
                onAudioFocusChange(it, "callback")
            }
            build()
        }
        val res = AudioManagerCompat.requestAudioFocus(manager, req)
        if (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            audioFocusRequest = req
            return true
        }
        return false
    }

    // This handles both "real" audio focus changes by the callbacks, which aren't
    // really used anymore after Android 12 (except for AUDIOFOCUS_LOSS),
    // as well as actions equivalent to a focus change that we make up ourselves.
    private fun onAudioFocusChange(type: Int, source: String) {
        Log.v(TAG, "Audio focus changed: $type ($source)")
        if (ignoreAudioFocus || isFinishing)
            return
        when (type) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                // loss can occur in addition to ducking, so remember the old callback
                val oldRestore = audioFocusRestore
                val wasPlayerPaused = player.paused ?: false
                player.paused = true
                audioFocusRestore = {
                    oldRestore()
                    if (!wasPlayerPaused) player.paused = false
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                MPVLib.command(arrayOf("multiply", "volume", AUDIO_FOCUS_DUCKING.toString()))
                audioFocusRestore = {
                    val inv = 1f / AUDIO_FOCUS_DUCKING
                    MPVLib.command(arrayOf("multiply", "volume", inv.toString()))
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                audioFocusRestore()
                audioFocusRestore = {}
            }
        }
    }

    // UI

    /** dpad navigation */
    private var btnSelected = -1

    /** true if we're actually outputting any audio (includes the mute state, but not pausing) */
    private var isPlayingAudio = false

    private var useAudioUI = false

    private var lockedUI = false

    // Scope Material 3 to the dialog, keeping the video surface and overlay controls unchanged.
    private fun playerDialog() = MaterialAlertDialogBuilder(this)

    private fun pauseForDialog(): StateRestoreCallback {
        gestures.cancel()
        val useKeepOpen = when (noUIPauseMode) {
            "always" -> true
            "audio-only" -> isPlayingAudioOnly()
            else -> false // "never"
        }
        if (useKeepOpen) {
            // don't pause but set keep-open so mpv doesn't exit while the user is doing stuff
            val oldValue = MPVLib.getPropertyString("keep-open")
            MPVLib.setPropertyBoolean("keep-open", true)
            return {
                oldValue?.also { MPVLib.setPropertyString("keep-open", it) }
            }
        }

        // Pause playback during UI dialogs
        val wasPlayerPaused = player.paused ?: true
        player.paused = true
        return {
            if (!wasPlayerPaused)
                player.paused = false
        }
    }

    private val meter = FrameMeter()
    private fun toggleStats() {
        val prefs = getDefaultSharedPreferences(this)
        val edit = prefs.edit()
        statsMode = if (statsMode != PlaybackStats.OFF) {
            edit.putString("last_stats_mode", statsMode.key)
            PlaybackStats.OFF
        } else {
            PlaybackStats.from(prefs.getString("last_stats_mode", null))
                .takeUnless { it == PlaybackStats.OFF } ?: PlaybackStats.FPS
        }
        edit.putString("stats_mode", statsMode.key).apply()
        restartStats()
    }

    private val statsTick = object : Runnable {
        override fun run() {
            if (statsMode == PlaybackStats.OFF || activityIsStopped || isFinishing || isDestroyed) return
            val compact = portraitMode
            val fps = meter.sample(MPVLib.getPropertyString("framegen-stats"),
                SystemClock.elapsedRealtime(), compact)
            val drops = MPVLib.getPropertyInt("frame-drop-count") ?: 0
            val target = player.targetFps.roundToInt()
            val engine = if (activeMult > 1) "${engineLabel()} ×$activeMult" else "原帧率"
            val info = if (target > 0) "$engine   目标 $target FPS" else engine
            val text = when (statsMode) {
                PlaybackStats.FPS -> if (compact) "$fps   丢帧 $drops\n$info"
                    else "$fps\n${decoderLabel()}   $info\n${meter.drops(drops)}"
                PlaybackStats.VIDEO -> {
                    val width = MPVLib.getPropertyInt("video-params/w")
                    val height = MPVLib.getPropertyInt("video-params/h")
                    val size = if (width != null && height != null) "$width×$height" else ""
                    val codec = MPVLib.getPropertyString("video-format").orEmpty()
                    listOfNotNull("$size   $codec   ${decoderLabel()}", fps,
                        if (compact) null else player.refreshDetails()).joinToString("\n")
                }
                PlaybackStats.TIMING -> {
                    val timing = generationTiming ?: if (activeMult > 1) "补帧耗时采样中…" else "未启用补帧"
                    if (compact) "$info\n${timing.substringBefore('\n')}"
                    else listOfNotNull(info, fps, timing, player.refreshDetails()).joinToString("\n")
                }
                PlaybackStats.BUFFER -> {
                    val seconds = MPVLib.getPropertyDouble("demuxer-cache-duration")
                    val bytes = MPVLib.getPropertyDouble("demuxer-cache-state/total-bytes")
                    val duration = seconds?.takeIf { it.isFinite() && it >= 0 }?.let { "%.1f 秒".format(it) }
                    val size = bytes?.takeIf { it.isFinite() && it > 0 }?.let {
                        android.text.format.Formatter.formatFileSize(this@MPVActivity, it.toLong())
                    }
                    val buffer = listOfNotNull(duration, size).joinToString("   ").ifEmpty { "暂无数据" }
                    "缓存 $buffer\n$fps"
                }
                PlaybackStats.OFF -> return
            }
            (if (compact) binding.portraitPanel.stats else binding.statsTextView).text = text
            fadeHandler.postDelayed(this, 1000)
        }
    }

    private fun placeStats() {
        val visible = statsMode != PlaybackStats.OFF && !isInPictureInPictureMode
        binding.portraitPanel.stats.isVisible = visible && portraitMode
        binding.statsTextView.isVisible = visible && !portraitMode
    }

    private fun restartStats() {
        fadeHandler.removeCallbacks(statsTick)
        meter.reset()
        placeStats()
        val enabled = statsMode != PlaybackStats.OFF
        binding.fpsBtn.isSelected = enabled
        binding.fpsBtn.alpha = if (enabled) 1f else 0.72f
        if (enabled && !activityIsStopped) fadeHandler.post(statsTick)
    }

    private fun controlsShouldBeVisible(): Boolean {
        if (lockedUI)
            return false
        return useAudioUI || btnSelected != -1 || userIsOperatingSeekbar
    }

    /** Make controls visible, also controls the timeout until they fade. */
    private fun showControls() {
        if (lockedUI) {
            Log.w(TAG, "cannot show UI in locked mode")
            return
        }

        // remove all callbacks that were to be run for fading
        fadeHandler.removeCallbacks(fadeRunnable)
        binding.controls.animate().cancel()
        binding.topControls.animate().cancel()

        // reset controls alpha to be visible
        binding.controls.alpha = 1f
        binding.topControls.alpha = 1f

        if (binding.controls.visibility != View.VISIBLE) {
            binding.controls.visibility = View.VISIBLE
            binding.topControls.visibility = View.VISIBLE

            // System bars remain available by swiping from an edge.
            syncSystemBars()
        }

        // add a new callback to hide the controls once again
        if (!controlsShouldBeVisible())
            fadeHandler.postDelayed(fadeRunnable, CONTROLS_DISPLAY_TIMEOUT)
    }

    /** Hide controls instantly */
    fun hideControls() {
        if (controlsShouldBeVisible())
            return
        // use GONE here instead of INVISIBLE (which makes more sense) because of Android bug with surface views
        // see http://stackoverflow.com/a/12655713/2606891
        binding.controls.visibility = View.GONE
        binding.topControls.visibility = View.GONE

        syncSystemBars()
    }

    /** Start fading out the controls */
    private fun hideControlsFade() {
        fadeHandler.removeCallbacks(fadeRunnable)
        fadeHandler.post(fadeRunnable)
    }

    /**
     * Toggle visibility of controls (if allowed)
     * @return future visibility state
     */
    private fun toggleControls(): Boolean {
        if (lockedUI)
            return false
        if (controlsShouldBeVisible())
            return true
        return if (binding.controls.visibility == View.VISIBLE && !fadeRunnable.hasStarted) {
            hideControlsFade()
            false
        } else {
            showControls()
            true
        }
    }

    private fun showUnlockControls() {
        fadeHandler.removeCallbacks(fadeRunnable2)
        binding.unlockBtn.animate().setListener(null).cancel()

        binding.unlockBtn.alpha = 1f
        binding.unlockBtn.visibility = View.VISIBLE

        fadeHandler.postDelayed(fadeRunnable2, CONTROLS_DISPLAY_TIMEOUT)
    }

    override fun dispatchKeyEvent(ev: KeyEvent): Boolean {
        if (lockedUI) {
            showUnlockControls()
            return super.dispatchKeyEvent(ev)
        }

        // try built-in event handler first, forward all other events to libmpv
        val handled = interceptDpad(ev) ||
                (ev.action == KeyEvent.ACTION_DOWN && interceptKeyDown(ev)) ||
                player.onKey(ev)
        if (handled) {
            return true
        }
        return super.dispatchKeyEvent(ev)
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent?): Boolean {
        if (lockedUI)
            return super.dispatchGenericMotionEvent(ev)

        if (ev != null && ev.isFromSource(InputDevice.SOURCE_CLASS_POINTER)) {
            if (player.onPointerEvent(ev))
                return true
            // keep controls visible when mouse moves
            if (ev.actionMasked == MotionEvent.ACTION_HOVER_MOVE)
                showControls()
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_POINTER_DOWN) gestures.cancel()
        if (lockedUI) {
            if (ev.action == MotionEvent.ACTION_UP || ev.action == MotionEvent.ACTION_DOWN)
                showUnlockControls()
            if (portraitMode && ev.y >= binding.videoStage.bottom) return true
            return super.dispatchTouchEvent(ev)
        }

        if (super.dispatchTouchEvent(ev) && ev.actionMasked == MotionEvent.ACTION_DOWN &&
            binding.controls.isVisible && !fadeRunnable.hasStarted)
            showControls()
        return true
    }

    /**
     * Returns views eligible for dpad button navigation
     */
    private fun dpadButtons(): Sequence<View> {
        val groups = arrayOf(binding.transport, binding.controlsButtonGroup, binding.topControls)
        return sequence {
            for (g in groups) {
                if (g === binding.controlsButtonGroup && portraitMode) continue
                for (i in 0 until g.childCount) {
                    val view = g.getChildAt(i)
                    if (view.isEnabled && view.isVisible && view.isFocusable)
                        yield(view)
                }
            }
            if (binding.rotateBtn.isVisible) yield(binding.rotateBtn)
        }
    }

    private fun interceptDpad(ev: KeyEvent): Boolean {
        if (btnSelected == -1) { // UP and DOWN are always grabbed and overridden
            when (ev.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (ev.action == KeyEvent.ACTION_DOWN) { // activate dpad navigation
                        btnSelected = 0
                        updateSelectedDpadButton()
                        showControls()
                    }
                    return true
                }
            }
            return false
        }

        // this runs when dpad navigation is active:
        when (ev.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (ev.action == KeyEvent.ACTION_DOWN) { // deactivate dpad navigation
                    btnSelected = -1
                    updateSelectedDpadButton()
                    hideControlsFade()
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (ev.action == KeyEvent.ACTION_DOWN) {
                    btnSelected = (btnSelected + 1) % dpadButtons().count()
                    updateSelectedDpadButton()
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (ev.action == KeyEvent.ACTION_DOWN) {
                    val count = dpadButtons().count()
                    btnSelected = (count + btnSelected - 1) % count
                    updateSelectedDpadButton()
                }
                return true
            }
            KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_CENTER -> {
                if (ev.action == KeyEvent.ACTION_UP) {
                    val view = dpadButtons().elementAtOrNull(btnSelected)
                    // 500ms appears to be the standard
                    if (ev.eventTime - ev.downTime > 500L)
                        view?.performLongClick()
                    else
                        view?.performClick()
                }
                return true
            }
        }
        return false
    }

    private fun updateSelectedDpadButton() {
        val colorFocused = ContextCompat.getColor(this, R.color.tint_btn_bg_focused)
        val colorNoFocus = ContextCompat.getColor(this, R.color.tint_btn_bg_nofocus)

        dpadButtons().forEachIndexed { i, child ->
            if (i == btnSelected)
                child.setBackgroundColor(colorFocused)
            else
                child.setBackgroundColor(colorNoFocus)
        }
    }

    private fun interceptKeyDown(event: KeyEvent): Boolean {
        // intercept some keys to provide functionality "native" to
        // mpv-android even if libmpv already implements these
        var unhandled = 0

        when (event.unicodeChar.toChar()) {
            // (overrides a default binding)
            'j' -> cycleSub()
            '#' -> cycleAudio()

            else -> unhandled++
        }
        // Note: dpad center is bound according to how Android TV apps should generally behave,
        // see <https://developer.android.com/docs/quality-guidelines/tv-app-quality>.
        // Due to implementation inconsistencies enter and numpad enter need to perform the same
        // function (issue #963).
        when (event.keyCode) {
            // (no default binding)
            KeyEvent.KEYCODE_CAPTIONS -> cycleSub()
            KeyEvent.KEYCODE_MEDIA_AUDIO_TRACK -> cycleAudio()
            KeyEvent.KEYCODE_INFO -> toggleControls()
            KeyEvent.KEYCODE_MENU -> openTopMenu()
            KeyEvent.KEYCODE_GUIDE -> openTopMenu()
            KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_DPAD_CENTER -> player.cyclePause()

            // (overrides a default binding)
            KeyEvent.KEYCODE_ENTER -> player.cyclePause()

            else -> unhandled++
        }

        return unhandled < 2
    }

    private fun onBackPressedImpl() {
        if (lockedUI)
            return showUnlockControls()

        val notYetPlayed = psc.playlistCount - psc.playlistPos - 1
        if (notYetPlayed <= 0 || !playlistExitWarning) {
            finishWithResult(RESULT_OK, true)
            return
        }

        val restore = pauseForDialog()
        with (playerDialog()) {
            setMessage(getString(R.string.exit_warning_playlist, notYetPlayed))
            setPositiveButton(R.string.exit_playback) { _, _ -> finishWithResult(RESULT_OK, true) }
            setNegativeButton(R.string.continue_playback) { _, _ -> restore() }
            setOnCancelListener { restore() }
            show()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updatePlayerLayout(newConfig)
    }

    private fun syncSystemBars() {
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        bars.isAppearanceLightStatusBars = false
        bars.isAppearanceLightNavigationBars = portraitMode &&
            resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK != Configuration.UI_MODE_NIGHT_YES
        if (portraitMode) bars.show(WindowInsetsCompat.Type.systemBars())
        else bars.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun updatePlayerLayout(config: Configuration, pip: Boolean = isInPictureInPictureMode) {
        val wide = config.orientation == Configuration.ORIENTATION_LANDSCAPE
        val compact = !wide && !pip
        if (portraitMode != compact) gestures.cancel()
        binding.portraitPanel.root.isVisible = compact
        placeStats()
        binding.controlsButtonGroup.isVisible = !compact
        binding.fullTitleTextView.isVisible = !compact && !useAudioUI && showMediaTitle
        binding.rotateBtn.isVisible = rotatable && !pip && !isInMultiWindowMode
        binding.rotateBtn.contentDescription = if (wide) "切换到竖屏" else "切换到横屏"
        binding.rotateBtn.rotation = if (wide) 0f else 90f
        binding.controls.updateLayoutParams<MarginLayoutParams> {
            val margin = if (!controlsAtBottom && wide) Utils.convertDp(this@MPVActivity, 60f) else 0
            bottomMargin = margin
            leftMargin = margin
            rightMargin = margin
        }
        syncSystemBars()
        ViewCompat.requestApplyInsets(binding.root)
        if (compact && playbackHasStarted && activityIsForeground) refreshPortrait(true)
    }

    private fun onPiPModeChangedImpl(state: Boolean) {
        Log.v(TAG, "onPiPModeChanged($state)")
        updatePlayerLayout(resources.configuration, state)
        if (state) {
            gestures.cancel()
            lockedUI = true
            hideControls()
            return
        }

        unlockUI()
        // For whatever stupid reason Android provides no good detection for when PiP is exited
        // so we have to do this shit <https://stackoverflow.com/questions/43174507/#answer-56127742>
        // If we don't exit the activity here it will stick around and not be retrievable from the
        // recents screen, or react to onNewIntent().
        if (activityIsStopped) {
            // Note: On Android 12 or older there's another bug with this: the result will not
            // be delivered to the calling activity and is instead instantly returned the next
            // time, which makes it looks like the file picker is broken.
            finishWithResult(RESULT_OK, true)
        }
    }

    private fun playlistPrev() = MPVLib.command(arrayOf("playlist-prev"))
    private fun playlistNext() = MPVLib.command(arrayOf("playlist-next"))

    private fun showToast(msg: String, cancel: Boolean = false) {
        if (cancel)
            toast?.cancel()
        val message = Toast.makeText(this, msg, if (msg.length > 22) Toast.LENGTH_LONG else Toast.LENGTH_SHORT)
        if (cancel) toast = message
        message.apply {
            setGravity(Gravity.TOP or Gravity.CENTER_HORIZONTAL, 0, 0)
            show()
        }
    }

    // Intent/Uri parsing

    private fun parsePathFromIntent(intent: Intent): String? {
        fun safeResolveUri(u: Uri?): String? {
            return if (u != null && u.isHierarchical && !u.isRelative)
                resolveUri(u)
            else null
        }

        if (intent.action == DirectoryQueue.ACTION) return DirectoryQueue.take(intent)
        if (intent.action == RemotePlayback.ACTION) {
            val descriptor = RemotePlayback.take(intent) ?: return null
            remoteFiles.add(descriptor)
            return "fd://${descriptor.fd}"
        }
        return when (intent.action) {
            Intent.ACTION_VIEW -> {
                // Normal file open or URL view
                intent.data?.let { resolveUri(it) }
            }

            Intent.ACTION_SEND -> {
                // Handle single shared file or text link
                var parsed = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                if (parsed == null) {
                    parsed = intent.getStringExtra(Intent.EXTRA_TEXT)?.let {
                        Uri.parse(it.trim())
                    }
                }

                safeResolveUri(parsed)
            }

            Intent.ACTION_SEND_MULTIPLE -> {
                // Multiple shared files
                val uris = IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                if (!uris.isNullOrEmpty()) {
                    val paths = uris.mapNotNull { uri ->
                        safeResolveUri(uri)
                    }
                    if (paths.size == 1) {
                        return paths[0]
                    } else if (!paths.isEmpty()) {
                        // Use a memory playlist
                        val memoryUri = "memory://#EXTM3U\n${paths.joinToString("\n")}\n"
                        Log.v(TAG, "Created memory playlist URI (${paths.size})")
                        return memoryUri
                    }
                }
                return null
            }

            else -> {
                // Custom intent from MainScreenFragment
                intent.getStringExtra("filepath")
            }
        }
    }

    private fun resolveUri(data: Uri): String? {
        val filepath = when (data.scheme) {
            "file" -> data.path
            "content" -> translateContentUri(data)
            // mpv supports data URIs but needs data:// to pass it through correctly
            "data" -> "data://${data.schemeSpecificPart}"
            "http", "https", "rtmp", "rtmps", "rtp", "rtsp", "mms", "mmst", "mmsh",
            "tcp", "udp", "lavf", "ftp"
            -> data.toString()
            else -> null
        }

        if (filepath == null)
            Log.e(TAG, "unknown scheme: ${data.scheme}")
        return filepath
    }

    private fun translateContentUri(uri: Uri): String {
        val resolver = applicationContext.contentResolver
        Log.v(TAG, "Resolving content URI: $uri")
        try {
            resolver.openFileDescriptor(uri, "r")?.use { pfd ->
                // See if we can skip the indirection and read the real file directly
                val path = Utils.findRealPath(pfd.fd)
                if (path != null) {
                    Log.v(TAG, "Found real file path: $path")
                    return path
                }
            }
        } catch(e: Exception) {
            Log.e(TAG, "Failed to open content fd: $e")
        }

        // Otherwise, just let mpv open the content URI directly via ffmpeg
        return uri.toString()
    }

    private fun parseIntentExtras(extras: Bundle?) {
        onloadCommands.clear()
        if (extras == null)
            return

        fun pushOption(key: String, value: String) {
            onloadCommands.add(arrayOf("set", "file-local-options/${key}", value))
        }

        // Refer to http://mpv-android.github.io/mpv-android/intent.html
        if (extras.getByte("decode_mode") == 2.toByte())
            pushOption("hwdec", "no")
        if (extras.containsKey("subs")) {
            val subList = Utils.getParcelableArray<Uri>(extras, "subs")
            val subsToEnable = Utils.getParcelableArray<Uri>(extras, "subs.enable")

            for (suburi in subList) {
                val subfile = resolveUri(suburi) ?: continue
                val flag = if (subsToEnable.any { it == suburi }) "select" else "auto"

                Log.v(TAG, "Adding subtitles from intent extras: $subfile")
                onloadCommands.add(arrayOf("sub-add", subfile, flag))
            }
        }
        extras.getInt("position", 0).let {
            if (it > 0)
                pushOption("start", "${it / 1000f}")
        }
        extras.getString("title", "").let {
            if (!it.isNullOrEmpty())
                pushOption("force-media-title", it)
        }
        // TODO: `headers` would be good, maybe `tls_verify`
    }

    // UI (Part 2)

    data class TrackData(val trackId: Int, val trackType: String)
    private fun trackSwitchNotification(f: () -> TrackData) {
        val (track_id, track_type) = f()
        val trackPrefix = when (track_type) {
            "audio" -> getString(R.string.track_audio)
            "sub"   -> getString(R.string.track_subs)
            "video" -> "Video"
            else    -> "???"
        }

        val msg = if (track_id == -1) {
            "$trackPrefix ${getString(R.string.track_off)}"
        } else {
            val trackName = player.tracks[track_type]?.firstOrNull{ it.mpvId == track_id }?.name ?: "???"
            "$trackPrefix $trackName"
        }
        showToast(msg, true)
    }

    private fun cycleAudio() = trackSwitchNotification {
        player.cycleAudio(); TrackData(player.aid, "audio")
    }
    private fun cycleSub() = trackSwitchNotification {
        player.cycleSub(); TrackData(player.sid, "sub")
    }

    private fun selectTrack(type: String, get: () -> Int, set: (Int) -> Unit) {
        val tracks = player.tracks.getValue(type)
        val selectedMpvId = get()
        val selectedIndex = tracks.indexOfFirst { it.mpvId == selectedMpvId }
        val restore = pauseForDialog()

        with (playerDialog()) {
            setSingleChoiceItems(tracks.map { it.name }.toTypedArray(), selectedIndex) { dialog, item ->
                val trackId = tracks[item].mpvId

                set(trackId)
                dialog.dismiss()
                trackSwitchNotification { TrackData(trackId, type) }
            }
            setOnDismissListener { restore() }
            create().show()
        }
    }

    private fun pickAudio() = selectTrack("audio", { player.aid }, { player.aid = it })

    private fun pickSub() {
        val restore = pauseForDialog()
        val impl = SubTrackDialog(player)
        lateinit var dialog: AlertDialog
        impl.listener = { it, secondary ->
            if (secondary)
                player.secondarySid = it.mpvId
            else
                player.sid = it.mpvId
            dialog.dismiss()
            trackSwitchNotification { TrackData(it.mpvId, SubTrackDialog.TRACK_TYPE) }
        }

        dialog = with (playerDialog()) {
            val inflater = LayoutInflater.from(context)
            setView(impl.buildView(inflater))
            setOnDismissListener {
                restore()
                refreshPortrait()
            }
            create()
        }
        dialog.show()
    }

    private fun openPlaylistMenu(restore: StateRestoreCallback) {
        lateinit var dialog: AlertDialog
        val impl = PlaylistDialog(player) { dialog.dismiss() }

        impl.listeners = object : PlaylistDialog.Listeners {
            override fun pickFile() = pickDocument { uri ->
                if (uri != null) {
                    MPVLib.command(arrayOf("loadfile", translateContentUri(uri), "append"))
                    impl.refresh()
                }
            }

            override fun openUrl() {
                val helper = Utils.OpenUrlDialog(playerDialog())
                with (helper) {
                    builder.setPositiveButton(R.string.dialog_ok) { _, _ ->
                        MPVLib.command(arrayOf("loadfile", helper.text, "append"))
                        impl.refresh()
                    }
                    builder.setNegativeButton(R.string.dialog_cancel) { dialog, _ -> dialog.cancel() }
                    create().show()
                }
            }

            override fun onItemPicked(item: MPVView.PlaylistItem) {
                MPVLib.setPropertyInt("playlist-pos", item.index)
                dialog.dismiss()
            }
        }

        dialog = with (playerDialog()) {
            val inflater = LayoutInflater.from(context)
            setView(impl.buildView(inflater))
            setOnDismissListener {
                restore()
                // Shuffle may reorder the list without changing its size or current index.
                refreshPortrait(true)
            }
            create()
        }
        dialog.show()
    }

    private fun pickDecoder() {
        val restore = pauseForDialog()

        val items = listOf(
            "硬件解码优先（补帧时自动回读）" to "mediacodec",
            "硬解回读（关闭补帧时也回读）" to FrameGenDecoder.COPY,
            "软件解码" to "no"
        )
        val selectedIndex = items.indexOfFirst { it.second == vfiDecoder.preferred }
        with (playerDialog()) {
            setTitle("选择视频解码方式")
            setSingleChoiceItems(items.map { it.first }.toTypedArray(), selectedIndex ) { dialog, idx ->
                val decoder = items[idx].second
                vfiDecoder.choose(decoder)
                notices.resetDecoder()
                updateVfi()
                dialog.dismiss()
            }
            setOnDismissListener { restore() }
            create().show()
        }
    }

    private fun cycleSpeed() {
        player.cycleSpeed()
    }

    private val remoteFiles = mutableListOf<android.os.ParcelFileDescriptor>()
    private var anvilInstalled = false
    private var anvilFailed = false
    private var lsfgFailed: FrameGenBackend? = null
    private var notices = FrameGenNotices()
    private var lsfgGpuFallback = false
    private val gpuTrial = GpuTrial()
    private var activeMult = 1
    private var activeBackend: FrameGenBackend? = null
    private var activeFlowWidth = 0
    private var generationTiming: String? = null
    private val activeLsfg get() = activeBackend?.lsfg == true
    private val activeGpu get() = activeBackend?.gpu == true
    private var failedMode: FrameGenBackend? = null
    private var seenLsfgHardware: FrameGenHardware? = null
    private var generating = false
    @Volatile private var pendingFileReset = false
    private val vfiDecoder = FrameGenDecoder()
    private var inputInfo = ""
    private var vfiReason = "等待视频信息"

    private fun canEvaluateGpuTrial(): Boolean =
        !pendingFileReset && !player.playbackPaused && holdSpeed == null &&
            player.playbackSpeed == 1.0 && !player.multiWindow &&
            FrameGen.multiplier(this) == activeMult

    private val anvilLog = object : MPVLib.LogObserver {
        override fun logMessage(prefix: String, level: Int, text: String) {
            if (text.contains("Failed to read LUT data from")) {
                eventUiHandler.post { if (!isDestroyed && !isFinishing) videoFilters.failed() }
                return
            }
            if (text.trim() == "FrameGen: remote queue read failed") {
                runOnUiThread { showToast("网络视频读取失败，已停止连播。请检查连接后重新打开目录。") }
                return
            }
            if (!text.contains("FrameGen: ") && !text.contains("ANVIL: bypass") &&
                !text.contains("LSFG Tier 2: unavailable") && !text.contains("LSFG Vulkan: unavailable") &&
                !text.contains("LSFG Hybrid: unavailable")) return
            eventUiHandler.post {
                if (isDestroyed || isFinishing || pendingFileReset || activeMult == 1) return@post
                val backend = activeBackend ?: return@post
                val engine = if (backend.lsfg) "LSFG" else "ANVIL"
                val hardware = when {
                    backend == FrameGenBackend.LSFG_HYBRID -> "HYBRID"
                    backend.gpu -> "GPU"
                    else -> "NPU"
                }
                when {
                    text.contains("FrameGen: $engine x$activeMult bypass=") && text.trim().endsWith(" $hardware") -> {
                        val reason = text.substringAfter("bypass=").substringBefore(' ')
                        notices.skippedSegment(reason)?.let { showToast(it) }
                    }
                    !activeGpu && text.trim().endsWith("FrameGen: $engine x$activeMult NPU over-budget") -> {
                        val prefs = getDefaultSharedPreferences(this@MPVActivity)
                        if (canEvaluateGpuTrial() &&
                            gpuTrial.start(activeMult, backend, FrameGen.model(this@MPVActivity),
                                prefs.getBoolean(FrameGen.autoKey(activeLsfg), true))) updateVfi()
                    }
                    !activeLsfg && text.contains("FrameGen: ANVIL x$activeMult timing ") -> {
                        val times = text.substringAfter(" timing ").trim().split(' ')
                        if (times.size == 4 && times[3] == hardware)
                            generationTiming = "每组平均 ${times[0]} ms  峰值 ${times[1]} ms" +
                                if (activeGpu) "" else "  推理 ${times[2]} ms"
                    }
                    activeLsfg && text.contains("FrameGen: LSFG x$activeMult timing ") -> {
                        val timings = text.substringAfter(" timing ").trim().split(' ')
                        if (timings.size >= 8 && timings[7] != hardware) return@post
                        if (timings.size >= 2) generationTiming = buildString {
                            append("每组补帧 平均 ${timings[0]} ms   峰值 ${timings[1]} ms")
                            if (timings.size >= 6) {
                                append("\n输入 ${timings[2]}   等待 ${timings[3]}   输出 ${timings[4]} ms")
                                if (!activeGpu && timings.size >= 12)
                                    append("\n光流 ${timings[8]}  合成 ${timings[9]}  缓存 ${timings[10]}  缩放 ${timings[11]} ms")
                                if (timings.size >= 7 && (timings[5] != "0" || timings[6] != "0"))
                                    append("\n复用 ${timings[5]}/24  切镜跳过 ${timings[6]} 组")
                            }
                        }
                    }
                    text.contains("FrameGen: input conversion failed") -> {
                        vfiDecoder.conversionFailed(player.hwdecActive)
                        updateVfi()
                    }
                    backend == FrameGenBackend.LSFG_HYBRID && text.contains("LSFG Hybrid: unavailable") ||
                        backend == FrameGenBackend.LSFG_NPU && text.contains("LSFG Tier 2: unavailable") &&
                            !FrameGen.model(this@MPVActivity).npuOnly -> {
                        lsfgGpuFallback = true
                        updateVfi()
                    }
                    activeLsfg && backend != FrameGenBackend.LSFG_HYBRID &&
                        text.contains(if (activeGpu) "LSFG Vulkan: unavailable" else "LSFG Tier 2: unavailable") -> {
                        if (activeGpu && gpuTrial.finish(true, activeMult, false)) {
                            notices.trialFailed()
                            updateVfi()
                            return@post
                        }
                        lsfgFailed = backend
                        updateVfi()
                    }
                    !activeLsfg && text.contains("ANVIL: bypass") -> {
                        if (activeGpu && gpuTrial.finish(false, activeMult, false)) {
                            notices.trialFailed()
                            updateVfi()
                            return@post
                        }
                        anvilFailed = true
                        updateVfi()
                    }
                    text.contains("FrameGen: $engine x$activeMult emitted=") && text.trim().endsWith(" $hardware") -> {
                        if (activeGpu && gpuTrial.finish(activeLsfg, activeMult, true)) {
                            val prefs = getDefaultSharedPreferences(this@MPVActivity)
                            if (canEvaluateGpuTrial() &&
                                prefs.getBoolean(FrameGen.autoKey(activeLsfg), true)) {
                                val key = gpuTrial.keyToSave(activeLsfg, activeMult,
                                    FrameGen.savedHardware(this@MPVActivity, activeLsfg, activeMult))
                                notices.trialSucceeded()
                                if (key == null) {
                                    updateVfi()
                                } else {
                                    prefs.edit().putString(key, FrameGenHardware.GPU.value).apply()
                                    showToast("GPU 试用成功，已将 $engine ${activeMult}× 全局设置为 GPU")
                                }
                            } else {
                                updateVfi()
                                return@post
                            }
                        }
                        generating = true
                        renderVfi()
                    }
                }
            }
        }
    }

    private fun updateVfi() {
        val w = MPVLib.getPropertyInt("video-params/w")
        val h = MPVLib.getPropertyInt("video-params/h")
        val fps = MPVLib.getPropertyDouble("container-fps") ?: 0.0
        val prefs = getDefaultSharedPreferences(this)
        val requested = FrameGen.multiplier(this)
        val saved = if (requested > 1) FrameGen.effectiveHardware(this, true, requested) else null
        val hybridEnabled = prefs.getBoolean(FrameGen.HYBRID, false)
        val temporaryGpu = gpuTrial.temporaryGpu(requested, saved, hybridEnabled)
        val lsfgHardware = if (gpuTrial.applies(true, requested) || temporaryGpu)
            FrameGenHardware.GPU else FrameGen.lsfgHardware(this)
        if (seenLsfgHardware != lsfgHardware) {
            seenLsfgHardware = lsfgHardware
            lsfgFailed = null
            lsfgGpuFallback = false
        }
        val model = FrameGen.model(this)
        val lsfgEnabled = prefs.getBoolean(FrameGen.LSFG, false)
        val nativeGpu = FrameGenRouting.needsNativeGpu(lsfgHardware, FrameGen.flowWidth(this), w, h)
        val backend = FrameGenRouting.select(
            if (gpuTrial.applies(false, requested)) FrameGenHardware.GPU else FrameGen.hardware(this, requested),
            if (lsfgGpuFallback || nativeGpu && !model.npuOnly) FrameGenHardware.GPU else lsfgHardware,
            lsfgEnabled, model.usable, lsfgFailed != null,
            fourth = FrameGen.fourth(this, model),
        )
        val lsfg = backend.lsfg
        val requestedGpu = backend.gpu
        if (failedMode != backend) {
            failedMode = backend
            anvilFailed = false
        }
        val engineError = when {
            nativeGpu && backend == FrameGenBackend.LSFG_NPU -> "NPU 片上内存不足，请将运动分析精度调为均衡"
            !requestedGpu && !anvilInstalled -> "缺少适配本机的 NPU 补帧资源"
            requestedGpu && anvilFailed -> "GPU 补帧启动失败，已按原帧率播放"
            !lsfg && !requestedGpu && anvilFailed -> "NPU 补帧启动失败，已按原帧率播放"
            else -> null
        }
        val input = FrameGenInput(w, h, fps,
            MPVLib.getPropertyString("video-params/pixelformat"),
            MPVLib.getPropertyString("video-params/gamma"),
            MPVLib.getPropertyString("video-params/colormatrix"),
            MPVLib.getPropertyBoolean("video-frame-info/interlaced") == true)
        videoFilters.onSource(input)
        val option = MPVLib.getPropertyString("hwdec") ?: return
        val active = player.hwdecActive
        val plan = vfiDecoder.plan(input, requested > 1, lsfg, option, active, engineError)
        vfiReason = plan.reason
        val mult = if (plan.reason.isEmpty()) requested else 1
        inputInfo = when {
            mult > 1 && input.tenBit -> "10-bit SDR → 8-bit 抖动转换"
            mult > 1 && input.pixel != "yuv420p" -> "${input.pixel} → YUV420P"
            else -> input.format.orEmpty()
        }
        setVfi(mult, backend.takeIf { mult > 1 })
        player.targetFps = FrameGenRouting.requestedHz(fps, mult)
        plan.switchTo?.let { MPVLib.setPropertyString("hwdec", it) }
        if (pendingFileReset || !input.ready) return
        val cause = if (lsfgEnabled && requested > 1) FrameGenNotices.lsfgCause(
            backend, prefs.getBoolean(FrameGen.FOURTH, false),
            FrameGenHardware.from(saved, requested, allowHybrid = true),
            hybridEnabled, nativeGpu, lsfgFailed, lsfgGpuFallback, temporaryGpu
        ) else null
        notices.route(plan, requested, backend, cause, gpuTrial.applies(lsfg, mult),
            input.restrictionCode(lsfg))?.let { showToast(it) }
        // hwdec-current can still describe the last frame before reconfiguration.
        val settled = active?.takeIf { it == option || it == "no" && input.pixel != "mediacodec" }
        val decoder = notices.decoder(plan, vfiDecoder.preferred, settled)
        val conversion = if (mult > 1) notices.conversion(input, activeFlowWidth) else null
        val changes = listOfNotNull(decoder, conversion)
        if (changes.sumOf { it.length } > 29) changes.forEach { showToast(it) }
        else if (changes.isNotEmpty()) showToast(changes.joinToString("，"))
    }

    private fun setVfi(mult: Int, backend: FrameGenBackend?) {
        if (backend?.gpu != true || !gpuTrial.applies(backend.lsfg, mult)) gpuTrial.cancel()
        val flowWidth = if (backend?.lsfg == true) FrameGen.flowWidth(this) else 0
        if (mult != activeMult || backend != activeBackend || flowWidth != activeFlowWidth) {
            meter.reset()
            if (activeBackend != null) MPVLib.command(arrayOf("vf", "remove", "@framegen"))
            activeMult = mult
            activeBackend = backend
            activeFlowWidth = flowWidth
            generationTiming = null
            generating = false
            if (backend != null) MPVLib.command(arrayOf("vf", "add", backend.filter(mult, flowWidth)))
        }
        renderVfi()
    }

    private fun renderVfi() {
        val unavailable = activeMult == 1 && vfiReason.isNotEmpty() && FrameGen.multiplier(this) > 1
        binding.toggleVfiBtn.apply {
            isEnabled = true
            text = when {
                unavailable -> when {
                    vfiReason.startsWith("HDR") -> "HDR 原帧"
                    vfiReason.startsWith("分辨率") -> "尺寸受限"
                    vfiReason.startsWith("片源帧率") -> "高帧率"
                    vfiReason.startsWith("隔行") -> "隔行视频"
                    vfiReason.contains("格式") -> "格式受限"
                    vfiReason.startsWith("正在") || vfiReason.startsWith("等待") -> "补帧准备"
                    else -> "补帧异常"
                }
                activeMult == 1 -> "补帧 关"
                !generating -> "补帧 $activeMult×…"
                else -> "补帧 $activeMult×"
            }
            alpha = if (generating) 1f else 0.75f
            contentDescription = when {
                unavailable -> "补帧不可用，$vfiReason"
                activeMult == 1 -> "补帧已关闭，点击选择倍率"
                !generating -> "正在等待 $activeMult 倍补帧"
                else -> "已开启 $activeMult 倍补帧"
            }
        }
    }

    private fun engineLabel() = activeBackend?.label.orEmpty()

    private fun toggleVfi() {
        val restore = pauseForDialog()
        val engine = engineLabel()
        val status = when {
            vfiReason.isNotEmpty() -> vfiReason
            activeMult == 1 -> "按原帧率播放"
            generating -> "$activeMult 倍补帧中（$engine）"
            else -> "正在等待 $activeMult 倍补帧（$engine）"
        }
        val fps = MPVLib.getPropertyDouble("container-fps") ?: 0.0
        val choices = (1..4).map {
            val label = when {
                it == 1 -> "关闭补帧"
                getDefaultSharedPreferences(this).getBoolean(FrameGen.LSFG, false) &&
                    FrameGen.model(this).usable -> "$it× · ${FrameGen.lsfgHardware(this, it).label}"
                else -> "$it× · ${FrameGen.hardware(this, it).name}"
            }
            if (fps <= 0) label else if (it == 1) "$label     原始 ${fps.roundToInt()} 帧/秒"
            else "$label     目标 ${(fps * it).roundToInt()} 帧/秒"
        }
        val estimated = player.estimatedVfFps?.takeIf { it.isFinite() && it > 0 }?.roundToInt()
        val refresh = player.refreshDetails()
        val builder = playerDialog()
        val header = FrameRateHeaderBinding.inflate(LayoutInflater.from(builder.context))
        header.status.text = status
        header.details.text = listOfNotNull(inputInfo.takeIf { it.isNotBlank() }, estimated?.let { "预计输出 $it 帧/秒" },
            refresh).joinToString(" · ")
        header.details.isVisible = header.details.text.isNotEmpty()
        builder.setCustomTitle(header.root)
            .setSingleChoiceItems(choices.toTypedArray(), FrameGen.multiplier(this) - 1) { d, index ->
                // Changing only the multiplier must not retry a failed decoder or repeat its toast.
                if (index == 0 || FrameGen.multiplier(this) == 1) vfiDecoder.retry()
                anvilFailed = false
                lsfgFailed = null
                lsfgGpuFallback = false
                getDefaultSharedPreferences(this).edit().putInt(FrameGen.MULT, index + 1).apply()
                updateVfi()
                d.dismiss()
            }.setOnDismissListener { restore() }.show()
    }

    private fun pickSpeed() {
        // TODO: replace this with SliderPickerDialog
        val picker = SpeedPickerDialog()

        val restore = pauseForDialog()
        genericPickerDialog(picker, R.string.title_speed_dialog, "speed") {
            restore()
        }
    }

    private fun goIntoPiP() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N)
            return
        updatePiPParams(true)
        enterPictureInPictureMode()
    }

    private fun lockUI() {
        gestures.cancel()
        listenForRotation(false)
        lockedUI = true
        hideControlsFade()
    }

    private fun unlockUI() {
        binding.unlockBtn.visibility = View.GONE
        lockedUI = false
        if (hasWindowFocus()) listenForRotation(true)
        showControls()
    }

    data class MenuItem(@IdRes val idRes: Int, val handler: () -> Boolean)
    private fun genericMenu(
            @LayoutRes layoutRes: Int, buttons: List<MenuItem>, hiddenButtons: Set<Int>,
            restoreState: StateRestoreCallback) {
        lateinit var dialog: AlertDialog

        val builder = playerDialog()
        val dialogView = LayoutInflater.from(builder.context).inflate(layoutRes, null)

        for (button in buttons) {
            val buttonView = dialogView.findViewById<Button>(button.idRes)
            buttonView.setOnClickListener {
                val ret = button.handler()
                if (ret) // restore state immediately
                    restoreState()
                dialog.dismiss()
            }
        }

        hiddenButtons.forEach { dialogView.findViewById<View>(it).isVisible = false }

        if (Utils.visibleChildren(dialogView) == 0) {
            Log.w(TAG, "Not showing menu because it would be empty")
            restoreState()
            return
        }

        dialogView.findViewById<android.widget.TextView>(R.id.menuTitle).setText(
            if (layoutRes == R.layout.dialog_top_menu) R.string.playback_settings_title
            else R.string.advanced_settings_title)
        dialogView.findViewById<View>(R.id.closeBtn).setOnClickListener { dialog.cancel() }

        with (builder) {
            setView(dialogView)
            setOnCancelListener { restoreState() }
            dialog = create()
        }
        dialog.show()
    }

    private fun openTopMenu() {
        val restoreState = pauseForDialog()

        fun addTrack(command: String) = pickDocument { uri ->
            if (uri != null) MPVLib.command(arrayOf(command, translateContentUri(uri), "cached"))
            restoreState()
        }

        val hiddenButtons = mutableSetOf<Int>()
        val buttons: MutableList<MenuItem> = mutableListOf(
                MenuItem(R.id.filterBtn) {
                    hideControls()
                    videoFilters.show(restoreState)
                    false
                },
                MenuItem(R.id.audioBtn) { addTrack("audio-add"); false },
                MenuItem(R.id.subBtn) { addTrack("sub-add"); false },
                MenuItem(R.id.playlistBtn) {
                    openPlaylistMenu(restoreState); false
                },
                MenuItem(R.id.backgroundBtn) {
                    // restoring state may (un)pause so do that first
                    restoreState()
                    backgroundPlayMode = "always"
                    player.paused = false
                    moveTaskToBack(true)
                    false
                },
                MenuItem(R.id.chapterBtn) {
                    val chapters = player.loadChapters()
                    if (chapters.isEmpty())
                        return@MenuItem true
                    val chapterArray = chapters.map {
                        val timecode = Utils.prettyTime(it.time.roundToInt())
                        if (!it.title.isNullOrEmpty())
                            getString(R.string.ui_chapter, it.title, timecode)
                        else
                            getString(R.string.ui_chapter_fallback, it.index+1, timecode)
                    }.toTypedArray()
                    val selectedIndex = MPVLib.getPropertyInt("chapter") ?: 0
                    with (playerDialog()) {
                        setSingleChoiceItems(chapterArray, selectedIndex) { dialog, item ->
                            MPVLib.setPropertyInt("chapter", chapters[item].index)
                            dialog.dismiss()
                        }
                        setOnDismissListener { restoreState() }
                        create().show()
                    }; false
                },
                MenuItem(R.id.chapterPrev) {
                    MPVLib.command(arrayOf("add", "chapter", "-1")); true
                },
                MenuItem(R.id.chapterNext) {
                    MPVLib.command(arrayOf("add", "chapter", "1")); true
                },
                MenuItem(R.id.advancedBtn) { openAdvancedMenu(restoreState); false },
                MenuItem(R.id.orientationBtn) {
                    cycleOrientation()
                    true
                }
        )

        if (!binding.rotateBtn.isVisible)
            hiddenButtons.add(R.id.orientationBtn)
        if (useAudioUI)
            hiddenButtons.add(R.id.filterBtn)
        if (!isPlayingAudio)
            hiddenButtons.add(R.id.backgroundBtn)
        if ((MPVLib.getPropertyInt("chapter-list/count") ?: 0) == 0)
            hiddenButtons.add(R.id.rowChapter)
        /******/

        genericMenu(R.layout.dialog_top_menu, buttons, hiddenButtons, restoreState)
    }

    private fun genericPickerDialog(
        picker: PickerDialog, @StringRes titleRes: Int, property: String,
        restoreState: StateRestoreCallback
    ) {
        val dialog = with(playerDialog()) {
            setTitle(titleRes)
            val inflater = LayoutInflater.from(context)
            setView(picker.buildView(inflater))
            setPositiveButton(R.string.dialog_ok) { _, _ ->
                picker.number?.let {
                    if (picker.isInteger())
                        MPVLib.setPropertyInt(property, it.toInt())
                    else
                        MPVLib.setPropertyDouble(property, it)
                }
            }
            setNegativeButton(R.string.dialog_cancel) { dialog, _ -> dialog.cancel() }
            setOnDismissListener { restoreState() }
            create()
        }

        picker.number = MPVLib.getPropertyDouble(property)
        dialog.show()
    }

    private fun openAdvancedMenu(restoreState: StateRestoreCallback) {
        /******/
        val hiddenButtons = mutableSetOf<Int>()
        val buttons: MutableList<MenuItem> = mutableListOf(
                MenuItem(R.id.subSeekPrev) {
                    MPVLib.command(arrayOf("sub-seek", "-1")); true
                },
                MenuItem(R.id.subSeekNext) {
                    MPVLib.command(arrayOf("sub-seek", "1")); true
                },
                MenuItem(R.id.statsBtn) {
                    toggleStats(); true
                },
                MenuItem(R.id.aspectBtn) {
                    val ratios = resources.getStringArray(R.array.aspect_ratios)
                    with (playerDialog()) {
                        setItems(R.array.aspect_ratio_names) { dialog, item ->
                            if (ratios[item] == "panscan") {
                                MPVLib.setPropertyString("video-aspect-override", "-1")
                                MPVLib.setPropertyDouble("panscan", 1.0)
                            } else {
                                MPVLib.setPropertyString("video-aspect-override", ratios[item])
                                MPVLib.setPropertyDouble("panscan", 0.0)
                            }
                            dialog.dismiss()
                        }
                        setOnDismissListener { restoreState() }
                        create().show()
                    }; false
                },
        )

        // contrast, brightness and others get a -100 to 100 slider
        val basicIds = arrayOf(R.id.contrastBtn, R.id.brightnessBtn, R.id.gammaBtn, R.id.saturationBtn)
        val basicProps = arrayOf("contrast", "brightness", "gamma", "saturation")
        val basicTitles = arrayOf(R.string.contrast, R.string.video_brightness, R.string.gamma, R.string.saturation)
        basicIds.forEachIndexed { index, id ->
            buttons.add(MenuItem(id) {
                val slider = SliderPickerDialog(-100.0, 100.0, 1, R.string.format_fixed_number)
                genericPickerDialog(slider, basicTitles[index], basicProps[index], restoreState)
                false
            })
        }

        // audio / sub delay get a decimal picker
        buttons.add(MenuItem(R.id.audioDelayBtn) {
            val picker = DecimalPickerDialog(-600.0, 600.0)
            genericPickerDialog(picker, R.string.audio_delay, "audio-delay", restoreState)
            false
        })
        buttons.add(MenuItem(R.id.subDelayBtn) {
            val picker = SubDelayDialog(-600.0, 600.0)
            val dialog = with(playerDialog()) {
                setTitle(R.string.sub_delay)
                val inflater = LayoutInflater.from(context)
                setView(picker.buildView(inflater))
                setPositiveButton(R.string.dialog_ok) { _, _ ->
                    picker.delay1?.let { player.subDelay = it }
                    picker.delay2?.let { player.secondarySubDelay = it }
                }
                setNegativeButton(R.string.dialog_cancel) { dialog, _ -> dialog.cancel() }
                setOnDismissListener { restoreState() }
                create()
            }

            picker.delay1 = player.subDelay ?: 0.0
            picker.delay2 = if (player.secondarySid != -1) player.secondarySubDelay else null
            dialog.show()
            false
        })

        if (player.vid == -1)
            hiddenButtons.addAll(arrayOf(R.id.rowVideo1, R.id.rowVideo2, R.id.aspectBtn))
        if (player.aid == -1 || player.vid == -1)
            hiddenButtons.add(R.id.audioDelayBtn)
        if (player.sid == -1)
            hiddenButtons.addAll(arrayOf(R.id.subDelayBtn, R.id.rowSubSeek))
        /******/

        genericMenu(R.layout.dialog_advanced_menu, buttons, hiddenButtons, restoreState)
    }

    private fun cycleOrientation() {
        if (!rotatable || isInMultiWindowMode || isInPictureInPictureMode) return
        gestures.cancel()
        eventUiHandler.removeCallbacks(applyTilt)
        rotation.settle()
        requestAxis(resources.configuration.orientation != Configuration.ORIENTATION_LANDSCAPE)
    }

    private fun requestAxis(landscape: Boolean) {
        requestedOrientation = when {
            !landscape -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            getDefaultSharedPreferences(this).getBoolean("player_sensor_rotation", true) ->
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        }
    }

    private fun startOrientation() {
        if (!rotatable || isInMultiWindowMode || isInPictureInPictureMode) return
        rotation.reset()
        eventUiHandler.removeCallbacks(applyTilt)
        if (getDefaultSharedPreferences(this).getBoolean("player_start_landscape", false)) requestAxis(true)
        else requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED
    }

    private fun listenForRotation(active: Boolean) {
        if (!rotatable) return
        eventUiHandler.removeCallbacks(applyTilt)
        rotation.reset()
        val enabled = getDefaultSharedPreferences(this).getBoolean("player_sensor_rotation", true)
        if (active && !enabled && requestedOrientation == ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE)
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED
        if (active && enabled && tiltListener.canDetectOrientation()) tiltListener.enable()
        else tiltListener.disable()
    }

    private var documentCallback: ((Uri?) -> Unit)? = null
    private val documentPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val callback = documentCallback
        documentCallback = null
        callback?.invoke(uri)
    }

    private fun pickDocument(callback: (Uri?) -> Unit) {
        documentCallback = callback
        // Many providers report subtitles and uncommon audio formats as generic files.
        documentPicker.launch(arrayOf("*/*"))
    }

    private fun refreshUi() {
        // forces update of entire UI, used when resuming the activity
        updatePlaybackStatus(psc.pause)
        updatePlaybackPos(psc.positionSec)
        updatePlaybackDuration(psc.durationSec)
        updateAudioUI()
        refreshPortrait(true)
        updateMetadataDisplay()
        updateDecoderButton()
        updateSpeedButton()
        updatePlaylistButtons()
        player.loadTracks()
    }

    private fun updateAudioUI() {
        val audio = isPlayingAudioOnly()
        if (useAudioUI == audio) return
        useAudioUI = audio
        binding.titleTextView.isVisible = audio
        binding.minorTitleTextView.isVisible = audio
        binding.fullTitleTextView.isVisible = !portraitMode && !audio && showMediaTitle
        binding.portraitPanel.decoder.isVisible = !audio
        binding.portraitPanel.subtitles.isVisible = !audio
        binding.cycleSubsBtn.isVisible = !audio
        binding.cycleDecoderBtn.isVisible = !audio
        binding.toggleVfiBtn.isVisible = !audio
        updateMetadataDisplay()
        if (audio) showControls() else hideControls()
        updatePlaylistButtons()
    }

    private fun updateMetadataDisplay() {
        refreshPortrait()
        if (!useAudioUI) {
            if (showMediaTitle)
                binding.fullTitleTextView.text = psc.meta.formatTitle()
        } else {
            binding.titleTextView.text = psc.meta.formatTitle()
            binding.minorTitleTextView.text = psc.meta.formatArtistAlbum()
        }
    }

    private fun updatePlaybackPos(position: Int) {
        binding.playbackPositionTxt.text = Utils.prettyTime(position)
        if (useTimeRemaining) {
            val diff = psc.durationSec - position
            binding.playbackDurationTxt.text = if (diff <= 0)
                "-00:00"
            else
                Utils.prettyTime(-diff, true)
        }
        if (!userIsOperatingSeekbar)
            binding.playbackSeekbar.progress = position * SEEK_BAR_PRECISION
    }

    private fun updatePlaybackDuration(duration: Int) {
        refreshPortrait()
        if (!useTimeRemaining)
            binding.playbackDurationTxt.text = Utils.prettyTime(duration)
        if (!userIsOperatingSeekbar)
            binding.playbackSeekbar.max = duration * SEEK_BAR_PRECISION
    }

    private fun updatePlaybackStatus(paused: Boolean) {
        player.playbackPaused = paused
        val r = if (paused) R.drawable.ic_play_arrow_black_24dp else R.drawable.ic_pause_black_24dp
        binding.playBtn.setImageResource(r)

        updatePiPParams()
        if (paused) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun decoderLabel() = when (player.hwdecActive) {
        null -> "准备解码"
        "no" -> "软件解码"
        FrameGenDecoder.COPY -> "硬解回读"
        else -> "硬件解码"
    }

    private fun updateDecoderButton() {
        val label = decoderLabel()
        binding.cycleDecoderBtn.text = label
        binding.portraitPanel.decoder.text = label
        binding.cycleDecoderBtn.contentDescription = "当前为$label，点击选择解码方式"
    }

    private fun updateSpeedButton() {
        binding.cycleSpeedBtn.text = getString(R.string.ui_speed, psc.speed)
    }

    private fun updatePlaylistButtons() {
        val plCount = psc.playlistCount
        val plPos = psc.playlistPos
        portrait.updateQueue(plCount, plPos)

        binding.queueBtn.text = if (plCount > 1) "${plPos + 1} / $plCount" else "播放列表"
        binding.queueBtn.contentDescription = "播放列表，当前第 ${plPos + 1} 个，共 $plCount 个"
        if (!useAudioUI && plCount <= 1) {
            // use View.GONE so the buttons won't take up any space
            binding.prevBtn.visibility = View.GONE
            binding.nextBtn.visibility = View.GONE
            return
        }
        binding.prevBtn.visibility = View.VISIBLE
        binding.nextBtn.visibility = View.VISIBLE

        val g = 0x66ffffff
        val w = ContextCompat.getColor(this, R.color.tint_normal)
        binding.prevBtn.imageTintList = ColorStateList.valueOf(if (plPos == 0) g else w)
        binding.nextBtn.imageTintList = ColorStateList.valueOf(if (plPos == plCount-1) g else w)
    }

    private fun refreshPortrait(reload: Boolean = false) {
        if (!portraitMode || !playbackHasStarted || !activityIsForeground) return
        binding.root.aspect = player.getVideoAspect() ?: 0.0
        portrait.updateQueue(psc.playlistCount, psc.playlistPos, reload)
        portrait.updateMedia(psc.meta.formatTitle(), psc.durationSec, showMediaTitle)
    }

    @RequiresApi(26)
    private fun makeRemoteAction(@DrawableRes icon: Int, @StringRes title: Int, intentAction: String): RemoteAction {
        val intent = NotificationButtonReceiver.createIntent(this, intentAction)
        return RemoteAction(Icon.createWithResource(this, icon), getString(title), "", intent)
    }

    /**
     * Update Picture-in-picture parameters. Will only run if in PiP mode unless
     * `force` is set.
     */
    private fun updatePiPParams(force: Boolean = false) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O)
            return
        if (!isInPictureInPictureMode && !force)
            return

        val playPauseAction = if (psc.pause)
            makeRemoteAction(R.drawable.ic_play_arrow_black_24dp, R.string.btn_play, "PLAY_PAUSE")
        else
            makeRemoteAction(R.drawable.ic_pause_black_24dp, R.string.btn_pause, "PLAY_PAUSE")
        val actions = mutableListOf<RemoteAction>()
        if (psc.playlistCount > 1) {
            actions.add(makeRemoteAction(
                R.drawable.ic_skip_previous_black_24dp, R.string.dialog_prev, "ACTION_PREV"
            ))
            actions.add(playPauseAction)
            actions.add(makeRemoteAction(
                R.drawable.ic_skip_next_black_24dp, R.string.dialog_next, "ACTION_NEXT"
            ))
        } else {
            actions.add(playPauseAction)
        }

        val params = with(PictureInPictureParams.Builder()) {
            val aspect = player.getVideoAspect() ?: 0.0
            setAspectRatio(Rational(aspect.times(10000).toInt(), 10000))
            setActions(actions)
        }
        try {
            setPictureInPictureParams(params.build())
        } catch (e: IllegalArgumentException) {
            // Android has some limits of what the aspect ratio can be
            params.setAspectRatio(Rational(1, 1))
            setPictureInPictureParams(params.build())
        }
    }

    // Media Session handling

    private val mediaSessionCallback = object : MediaSessionCompat.Callback() {
        override fun onPause() {
            player.paused = true
        }
        override fun onPlay() {
            player.paused = false
        }
        override fun onSeekTo(pos: Long) {
            player.timePos = seekTarget(pos / 1000.0, psc.duration / 1000.0)
        }
        override fun onSkipToNext() = playlistNext()
        override fun onSkipToPrevious() = playlistPrev()
        override fun onSetRepeatMode(repeatMode: Int) {
            MPVLib.setPropertyString("loop-playlist",
                if (repeatMode == PlaybackStateCompat.REPEAT_MODE_ALL) "inf" else "no")
            MPVLib.setPropertyString("loop-file",
                if (repeatMode == PlaybackStateCompat.REPEAT_MODE_ONE) "inf" else "no")
        }
        override fun onSetShuffleMode(shuffleMode: Int) {
            player.changeShuffle(false, shuffleMode == PlaybackStateCompat.SHUFFLE_MODE_ALL)
        }
    }

    private fun initMediaSession(): MediaSessionCompat {
        /*
            https://developer.android.com/guide/topics/media-apps/working-with-a-media-session
            https://developer.android.com/guide/topics/media-apps/audio-app/mediasession-callbacks
            https://developer.android.com/reference/android/support/v4/media/session/MediaSessionCompat
         */
        val session = MediaSessionCompat(this, TAG)
        session.setFlags(0)
        session.setCallback(mediaSessionCallback)
        return session
    }

    private fun updateMediaSession() {
        synchronized (psc) {
            mediaSession?.let { psc.write(it) }
        }
    }

    // mpv events

    private fun eventPropertyUi(property: String, dummy: Any?, metaUpdated: Boolean) {
        if (!activityIsForeground) return
        when (property) {
            "track-list" -> player.loadTracks()
            "current-tracks/audio/selected", "current-tracks/video/image" -> updateAudioUI()
            "hwdec-current" -> {
                updateDecoderButton()
                if (!pendingFileReset) updateVfi()
            }
        }
        if (metaUpdated)
            updateMetadataDisplay()
    }

    private fun eventPropertyUi(property: String, value: Boolean) {
        if (!activityIsForeground) return
        when (property) {
            "pause" -> updatePlaybackStatus(value)
            "mute" -> { // indirectly from updateAudioPresence()
                updateAudioUI()
            }
        }
    }

    private fun eventPropertyUi(property: String, value: Long) {
        if (!activityIsForeground) return
        when (property) {
            "time-pos" -> updatePlaybackPos(psc.positionSec)
            "playlist-pos", "playlist-count" -> updatePlaylistButtons()
        }
    }

    private fun eventPropertyUi(property: String, value: Double) {
        if (!activityIsForeground) return
        when (property) {
            "duration/full" -> updatePlaybackDuration(psc.durationSec)
            "video-params/aspect", "video-params/rotate" -> {
                refreshPortrait()
                updatePiPParams()
            }
        }
    }

    private fun eventPropertyUi(property: String, value: String, metaUpdated: Boolean) {
        if (!activityIsForeground) return
        when (property) {
            "speed" -> updateSpeedButton()
        }
        if (metaUpdated)
            updateMetadataDisplay()
    }

    private fun resetFileState() {
        videoFilters.onSource(null)
        gpuTrial.reset()
        notices = FrameGenNotices()
        pendingFileReset = false
        gestures.cancel()
        meter.reset()
        vfiDecoder.retry()
        inputInfo = ""
        vfiReason = "等待视频信息"
        anvilFailed = false
        lsfgFailed = null
        lsfgGpuFallback = false
        player.targetFps = 0f
        setVfi(1, null)
    }

    private fun eventUi(eventId: Int) {
        if (!activityIsForeground) return
        when (eventId) {
            MpvEvent.MPV_EVENT_START_FILE -> if (pendingFileReset) resetFileState()
            MpvEvent.MPV_EVENT_VIDEO_RECONFIG, MpvEvent.MPV_EVENT_FILE_LOADED,
            MpvEvent.MPV_EVENT_PLAYBACK_RESTART -> {
                updateVfi()
                if (eventId != MpvEvent.MPV_EVENT_PLAYBACK_RESTART)
                    refreshPortrait(eventId == MpvEvent.MPV_EVENT_FILE_LOADED)
            }
        }
    }

    override fun eventProperty(property: String) {
        val metaUpdated = psc.update(property)
        if (metaUpdated)
            updateMediaSession()
        if (property == "loop-file" || property == "loop-playlist") {
            mediaSession?.setRepeatMode(when (player.getRepeat()) {
                2 -> PlaybackStateCompat.REPEAT_MODE_ONE
                1 -> PlaybackStateCompat.REPEAT_MODE_ALL
                else -> PlaybackStateCompat.REPEAT_MODE_NONE
            })
        } else if (property == "current-tracks/audio/selected") {
            updateAudioPresence()
        }

        if (property == "pause" || property == "current-tracks/audio/selected")
            handleAudioFocus()

        if (!activityIsForeground) return
        eventUiHandler.post { eventPropertyUi(property, null, metaUpdated) }
    }

    override fun eventProperty(property: String, value: Boolean) {
        if (property == "pause" && value) checkpointDirectory()
        val metaUpdated = psc.update(property, value)
        if (metaUpdated)
            updateMediaSession()
        if (property == "shuffle") {
            mediaSession?.setShuffleMode(if (value)
                PlaybackStateCompat.SHUFFLE_MODE_ALL
            else
                PlaybackStateCompat.SHUFFLE_MODE_NONE)
        } else if (property == "mute") {
            updateAudioPresence()
        }

        if (metaUpdated || property == "mute")
            handleAudioFocus()

        if (!activityIsForeground) return
        eventUiHandler.post { eventPropertyUi(property, value) }
    }

    override fun eventProperty(property: String, value: Long) {
        if (property == "time-pos") checkpointDirectory(force = false, observedSeconds = value)
        if (psc.update(property, value))
            updateMediaSession()

        if (!activityIsForeground) return
        eventUiHandler.post { eventPropertyUi(property, value) }
    }

    override fun eventProperty(property: String, value: Double) {
        if (psc.update(property, value))
            updateMediaSession()

        if (!activityIsForeground) return
        eventUiHandler.post { eventPropertyUi(property, value) }
    }

    override fun eventProperty(property: String, value: String) {
        val metaUpdated = psc.update(property, value)
        if (metaUpdated)
            updateMediaSession()

        if (!activityIsForeground) return
        eventUiHandler.post { eventPropertyUi(property, value, metaUpdated) }
    }

    @Volatile private var directoryProgress: DirectoryProgress? = null

    private fun checkpointDirectory(force: Boolean = true, observedSeconds: Long? = null) {
        val progress = directoryProgress ?: return
        progress.checkpoint(SystemClock.elapsedRealtime(), force, observedSeconds) {
            if (MPVLib.getPropertyString("path") == progress.uri) player.timePos else null
        }
    }

    override fun event(eventId: Int, endReason: Int) {
        if (eventId == MpvEvent.MPV_EVENT_END_FILE) {
            directoryProgress?.end(endReason == MpvEvent.MPV_END_FILE_REASON_EOF)
            directoryProgress = null
        }
        if (eventId == MpvEvent.MPV_EVENT_FILE_LOADED) {
            val progress = MPVLib.getPropertyString("path")?.takeIf { it.startsWith("fgvideo://") }
                ?.let { DirectoryQueue.fileLoaded(applicationContext, it, MPVLib.getPropertyDouble("duration/full")) }
            directoryProgress = progress
            if (progress != null && progress.resumeMs > 0)
                MPVLib.command(arrayOf("seek", (progress.resumeMs / 1000.0).toString(), "absolute+exact"))
        }
        if (eventId == MpvEvent.MPV_EVENT_SEEK) directoryProgress?.seeking()
        if (eventId == MpvEvent.MPV_EVENT_PLAYBACK_RESTART) {
            directoryProgress?.restart(SystemClock.elapsedRealtime())
        }
        if (eventId == MpvEvent.MPV_EVENT_SHUTDOWN)
            finishWithResult(if (playbackHasStarted) RESULT_OK else RESULT_CANCELED)

        if (eventId == MpvEvent.MPV_EVENT_START_FILE) {
            pendingFileReset = true
            for (c in onloadCommands)
                MPVLib.command(c)
            // The external intent's start position and subtitles are file-specific.
            onloadCommands.clear()
            playbackHasStarted = true
        }

        if (!activityIsForeground) return
        eventUiHandler.post { eventUi(eventId) }
    }

    // Gesture handler

    private var initialSeek = 0f
    private var initialBright = 0f
    private var initialVolume = 0
    private var tapAnchor = 0.0
    private var holdSpeed: Double? = null
    private var holdPaused = false

    private var maxVolume = 0
    /** 0 = initial, 1 = paused, 2 = was already paused */
    private var pausedForSeek = 0

    private fun fadeGestureText() {
        fadeHandler.removeCallbacks(fadeRunnable3)
        binding.gestureTextView.visibility = View.VISIBLE

        fadeHandler.postDelayed(fadeRunnable3, 500L)
    }

    private fun setHoldRate(rate: Int) {
        MPVLib.setPropertyInt("framegen-fast", rate)
        player.playbackSpeed = rate.toDouble()
        binding.gestureTextView.apply {
            text = getString(R.string.hold_fast_forward, rate)
            isVisible = true
        }
    }

    override fun onPropertyChange(p: PropertyChange, diff: Float) {
        val gestureTextView = binding.gestureTextView
        when (p) {
            /* Drag gestures */
            PropertyChange.Init -> {
                initialSeek = (psc.position / 1000f)
                initialBright = Utils.getScreenBrightness(this) ?: 0.5f
                with (audioManager!!) {
                    initialVolume = getStreamVolume(STREAM_TYPE)
                    maxVolume = if (isVolumeFixed)
                        0
                    else
                        getStreamMaxVolume(STREAM_TYPE)
                }
                if (!isPlayingAudio)
                    maxVolume = 0 // disallow volume gesture if no audio
                pausedForSeek = 0

                fadeHandler.removeCallbacks(fadeRunnable3)
                gestureTextView.isVisible = false
            }
            PropertyChange.Seek -> {
                // disable seeking when duration is unknown
                val duration = (psc.duration / 1000f)
                if (duration == 0f || initialSeek < 0)
                    return
                if (smoothSeekGesture && pausedForSeek == 0) {
                    pausedForSeek = if (psc.pause) 2 else 1
                    if (pausedForSeek == 1)
                        player.paused = true
                }

                val newPosExact = seekTarget((initialSeek + diff).toDouble(), duration.toDouble())
                val newPos = newPosExact.roundToInt()
                val newDiff = (newPosExact - initialSeek).roundToInt()
                if (smoothSeekGesture) {
                    player.timePos = newPosExact // (exact seek)
                } else {
                    // seek faster than assigning to timePos but less precise
                    MPVLib.command(arrayOf("seek", "$newPosExact", "absolute+keyframes"))
                }
                // Note: don't call updatePlaybackPos() here because mpv will seek a timestamp
                // actually present in the file, and not the exact one we specified.

                val posText = Utils.prettyTime(newPos)
                val diffText = Utils.prettyTime(newDiff, true)
                gestureTextView.text = getString(R.string.ui_seek_distance, posText, diffText)
                gestureTextView.isVisible = true
            }
            PropertyChange.Volume -> {
                if (maxVolume == 0)
                    return
                val newVolume = (initialVolume + (diff * maxVolume).toInt()).coerceIn(0, maxVolume)
                val newVolumePercent = 100 * newVolume / maxVolume
                audioManager!!.setStreamVolume(STREAM_TYPE, newVolume, 0)

                gestureTextView.text = getString(R.string.ui_volume, newVolumePercent)
                gestureTextView.isVisible = true
            }
            PropertyChange.Bright -> {
                val lp = window.attributes
                val newBright = (initialBright + diff).coerceIn(0f, 1f)
                lp.screenBrightness = newBright
                window.attributes = lp

                gestureTextView.text = getString(R.string.ui_brightness, (newBright * 100).roundToInt())
                gestureTextView.isVisible = true
            }
            PropertyChange.Finalize -> {
                if (pausedForSeek == 1)
                    player.paused = false
                gestureTextView.visibility = View.GONE
            }

            /* Tap gestures */
            PropertyChange.ToggleControls -> toggleControls()
            PropertyChange.HoldStart -> {
                if (holdSpeed != null || !playbackHasStarted) return
                holdSpeed = player.playbackSpeed ?: 1.0
                holdPaused = player.paused == true
                if (activeMult > 1) showToast("快进时暂停补帧，松开后恢复")
                setHoldRate(diff.toInt())
                if (holdPaused) player.paused = false
                fadeHandler.removeCallbacks(fadeRunnable3)
            }
            PropertyChange.HoldRateChange -> {
                if (holdSpeed != null) setHoldRate(diff.toInt())
            }
            PropertyChange.HoldEnd -> {
                val speed = holdSpeed ?: return
                if (holdPaused) player.paused = true
                player.playbackSpeed = speed
                MPVLib.setPropertyInt("framegen-fast", 0)
                holdSpeed = null
                gestureTextView.isVisible = false
            }
            PropertyChange.SeekFixed -> {
                if (kotlin.math.abs(diff) == 1f) tapAnchor = player.timePos ?: psc.positionSec.toDouble()
                val steps = diff.toInt()
                val target = gestures.series.position(tapAnchor, steps, psc.duration / 1000.0)
                MPVLib.command(arrayOf("seek", target.toString(), "absolute+exact"))
                val sign = if (steps > 0) "+" else ""
                gestureTextView.text = "$sign${steps * 10} 秒   ·   ${Utils.prettyTime(target.toInt())}"
                fadeGestureText()
            }
            PropertyChange.PlayPause -> player.cyclePause()
            PropertyChange.Custom -> {
                val keycode = 0x10002 + diff.toInt()
                MPVLib.command(arrayOf("keypress", "0x%x".format(keycode)))
            }
        }
    }

    companion object {
        private const val TAG = "mpv"
        // how long should controls be displayed on screen (ms)
        private const val CONTROLS_DISPLAY_TIMEOUT = 2800L
        // how long controls fade to disappear (ms)
        private const val CONTROLS_FADE_DURATION = 500L
        // resolution (px) of the thumbnail displayed with playback notification
        private const val THUMB_SIZE = 384
        // smallest aspect ratio that is considered non-square
        // fraction to which audio volume is ducked on loss of audio focus
        private const val AUDIO_FOCUS_DUCKING = 0.5f
        // request codes for invoking other activities
        // action of result intent
        private const val RESULT_INTENT = "is.xyz.mpv.MPVActivity.result"
        // stream type used with AudioManager
        private const val STREAM_TYPE = AudioManager.STREAM_MUSIC
        // precision used by seekbar (1/s)
        private const val SEEK_BAR_PRECISION = 2
    }
}
