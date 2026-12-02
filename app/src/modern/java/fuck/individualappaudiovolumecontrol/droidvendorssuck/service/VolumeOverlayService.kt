package fuck.individualappaudiovolumecontrol.droidvendorssuck.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.ColorStateList
import android.database.ContentObserver
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.net.Uri
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.Button
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import fuck.individualappaudiovolumecontrol.droidvendorssuck.core.PlaybackUtils
import fuck.individualappaudiovolumecontrol.droidvendorssuck.core.ProfileUtils
import fuck.individualappaudiovolumecontrol.droidvendorssuck.core.SetupStatus
import fuck.individualappaudiovolumecontrol.droidvendorssuck.core.VolumeStore
import fuck.individualappaudiovolumecontrol.droidvendorssuck.core.OverlayPrefs
import fuck.individualappaudiovolumecontrol.droidvendorssuck.core.MarkerStyle
import fuck.individualappaudiovolumecontrol.droidvendorssuck.core.DiagnosticsStore
import fuck.individualappaudiovolumecontrol.droidvendorssuck.core.ForegroundAppResolver
import fuck.individualappaudiovolumecontrol.droidvendorssuck.core.AppIconLoader
import fuck.individualappaudiovolumecontrol.droidvendorssuck.core.VolumeUiState
import fuck.individualappaudiovolumecontrol.droidvendorssuck.core.withBiggerThumb
import fuck.individualappaudiovolumecontrol.droidvendorssuck.core.consumeHorizontalDrags
import android.widget.Toast
import fuck.individualappaudiovolumecontrol.droidvendorssuck.core.OutputLabelUtils
import fuck.individualappaudiovolumecontrol.droidvendorssuck.core.AudioSettingsPrefs
import fuck.individualappaudiovolumecontrol.droidvendorssuck.ui.GlassPanelDrawable
import fuck.individualappaudiovolumecontrol.droidvendorssuck.ui.applyGlass
import fuck.individualappaudiovolumecontrol.droidvendorssuck.ui.OverlayPermissionActivity
import fuck.individualappaudiovolumecontrol.droidvendorssuck.ui.SeekBarTicksView
import kotlin.math.abs

class VolumeOverlayService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private val volumeStore by lazy { VolumeStore(this) }
    private val overlayPrefs by lazy { OverlayPrefs(this) }
    private val diagnosticsStore by lazy { DiagnosticsStore(this) }
    private val foregroundResolver by lazy { ForegroundAppResolver(this) }
    private val audioManager by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    private val windowManager by lazy { getSystemService(Context.WINDOW_SERVICE) as WindowManager }
    private var overlayView: View? = null
    private var listContainer: LinearLayout? = null
    private var statusView: TextView? = null
    private var isWatching: Boolean = false
    private var lastVolumeSignature: String? = null
    private var stopAfterHide: Boolean = false
    private var autoHideEnabled: Boolean = true
    private var activeSignature: String? = null
    private var controlsEnabled: Boolean = true
    private var lastShowReason: String = DiagnosticsStore.OVERLAY_SIGNAL_MANUAL
    private var pollBackedOff: Boolean = false

    private val hideRunnable = Runnable {
        removeOverlay()
        if (stopAfterHide && !isWatching) {
            stopAfterHide = false
            stopSelf()
        }
    }

    private val autoRefreshRunnable = object : Runnable {
        override fun run() {
            if (overlayView?.parent == null) return
            if (overlayPrefs.isAutoRefreshEnabled()) {
                val signature = buildActiveSignature()
                // Skip the rebuild while a slider is being dragged so the touch
                // is never canceled and no stale value is written back.
                if (signature != activeSignature && !VolumeUiState.anyTouching()) {
                    activeSignature = signature
                    populateList()
                }
            }
            // The AudioPlaybackCallback already refreshes the list on real playback
            // changes. This timer is only needed while the root audio fallback is in
            // use, because dumpsys-only entries have no listener API; without it,
            // stop polling entirely.
            if (!PlaybackUtils.shouldUseRootAudioFallback(this@VolumeOverlayService, overlayPrefs)) {
                return
            }
            handler.postDelayed(this, AUTO_REFRESH_MS)
        }
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!isWatching) return
            if (isPlaybackIdle()) {
                // Nothing is playing: the overlay would not show anything, so stop
                // reading stream volumes twice a second. Re-check playback presence
                // at a slow idle cadence; the playback callback re-arms fast
                // polling as soon as playback starts.
                pollBackedOff = true
                handler.postDelayed(this, POLL_IDLE_INTERVAL_MS)
                return
            }
            pollBackedOff = false
            handleVolumeSignal(DiagnosticsStore.OVERLAY_SIGNAL_POLL)
            handler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            onPlaybackChanged(configs)
        }
    }

    private val volumeObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            onVolumeChanged()
        }
    }

    private val volumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val action = intent.action ?: return
            if (action != VOLUME_CHANGED_ACTION &&
                action != STREAM_MUTE_CHANGED_ACTION &&
                action != MASTER_MUTE_CHANGED_ACTION &&
                action != RINGER_MODE_CHANGED_ACTION
            ) {
                return
            }
            handleVolumeSignal(DiagnosticsStore.OVERLAY_SIGNAL_BROADCAST, force = true)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        when (action) {
            ACTION_START_WATCH -> startWatching()
            ACTION_STOP_WATCH -> {
                stopWatching()
                stopSelf()
            }
            ACTION_TOGGLE_PAUSE -> {
                val paused = !overlayPrefs.isOverlayPaused()
                setOverlayPaused(paused, fromUser = true)
            }
            ACTION_SHOW -> {
                if (overlayPrefs.isOverlayPaused()) {
                    setOverlayPaused(false, fromUser = true)
                }
                diagnosticsStore.recordOverlaySignal(DiagnosticsStore.OVERLAY_SIGNAL_MANUAL)
                lastShowReason = intent.getStringExtra(EXTRA_SHOW_REASON)
                    ?: DiagnosticsStore.OVERLAY_SIGNAL_MANUAL
                showOverlay(stopWhenHidden = false, autoHide = false)
            }
            null -> {
                if (overlayPrefs.isOverlayEnabled()) {
                    startWatching()
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopWatching(clearPrefs = false)
        removeOverlay()
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiping the app away from recents must not kill the overlay watcher.
        // The default Service.onTaskRemoved() calls stopSelf(), which stops the
        // watcher (and with it the volume-button overlay). Keep running: the
        // foreground state (mediaPlayback) holds the process alive, and
        // START_STICKY restarts the service if the system still kills it.
        // Deliberately do NOT call super.onTaskRemoved() (it stops the service).
        // Explicit user stops (ACTION_STOP_WATCH / hide-after-stop) are still
        // handled by their own stopSelf() calls and are unaffected.
    }

    private fun startWatching() {
        if (isWatching) return
        if (!canDrawOverlays()) {
            launchPermissionActivity()
            return
        }
        overlayPrefs.setOverlayEnabled(true)
        registerVolumeObservers()
        lastVolumeSignature = currentVolumeSignature()
        val filter = IntentFilter().apply {
            addAction(VOLUME_CHANGED_ACTION)
            addAction(STREAM_MUTE_CHANGED_ACTION)
            addAction(MASTER_MUTE_CHANGED_ACTION)
            addAction(RINGER_MODE_CHANGED_ACTION)
        }
        registerReceiver(volumeReceiver, filter)
        audioManager.registerAudioPlaybackCallback(playbackCallback, null)
        isWatching = true
        diagnosticsStore.recordOverlayWatchStart()
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        handler.postDelayed(pollRunnable, POLL_INTERVAL_MS)
    }

    private fun stopWatching(clearPrefs: Boolean = true) {
        if (!isWatching) return
        runCatching { contentResolver.unregisterContentObserver(volumeObserver) }
        runCatching { unregisterReceiver(volumeReceiver) }
        runCatching { audioManager.unregisterAudioPlaybackCallback(playbackCallback) }
        handler.removeCallbacks(pollRunnable)
        isWatching = false
        if (clearPrefs) {
            overlayPrefs.setOverlayEnabled(false)
        }
        diagnosticsStore.recordOverlayWatchStop()
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun onVolumeChanged() {
        handleVolumeSignal(DiagnosticsStore.OVERLAY_SIGNAL_OBSERVER, force = true)
    }

    /**
     * Event-driven replacement for the periodic overlay refresh: playback config
     * changes refresh a visible overlay immediately, and starting playback re-arms
     * the volume-key fallback poll at full cadence.
     */
    private fun onPlaybackChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
        val list = configs ?: return
        if (!isWatching) return
        if (list.isNotEmpty() && pollBackedOff) {
            pollBackedOff = false
            handler.removeCallbacks(pollRunnable)
            handler.postDelayed(pollRunnable, POLL_INTERVAL_MS)
        }
        if (overlayView?.parent != null) {
            val signature = buildActiveSignature()
            // Skip the rebuild while a slider is being dragged so the touch is
            // never canceled and no stale value is written back. The signature
            // is left unchanged so a later event re-checks and catches up.
            if (signature != activeSignature && !VolumeUiState.anyTouching()) {
                activeSignature = signature
                populateList()
            }
        }
    }

    /** Cheap "is anything playing" check. Root fallback adds a dumpsys query only while in use. */
    private fun isPlaybackIdle(): Boolean {
        if (PlaybackUtils.getActivePlaybackConfigurationsSafe(this, diagnosticsStore).isNotEmpty()) {
            return false
        }
        if (PlaybackUtils.shouldUseRootAudioFallback(this, overlayPrefs)) {
            return !PlaybackUtils.hasNonIgnoredPlayback(this, packageManager, overlayPrefs, diagnosticsStore)
        }
        return true
    }

    private fun handleVolumeSignal(reason: String, force: Boolean = false) {
        val signature = currentVolumeSignature()
        if (!force && signature == lastVolumeSignature) return
        lastVolumeSignature = signature
        diagnosticsStore.recordOverlaySignal(reason)
        if (shouldSuppressOverlaySignal()) return
        lastShowReason = reason
        showOverlay(stopWhenHidden = false, autoHide = overlayPrefs.isAutoHideEnabled())
    }

    private fun shouldSuppressOverlaySignal(): Boolean {
        val focused = foregroundResolver.getForegroundPackage()
        if (!focused.isNullOrBlank()) {
            overlayPrefs.setLastFocusedPackage(focused)
        }
        if (overlayPrefs.isOverlayPaused()) return true
        if (overlayPrefs.shouldSuppressForFocusedPackage()) return true
        val snoozeUntil = overlayPrefs.getOverlaySnoozeUntil()
        if (snoozeUntil > 0L && SystemClock.elapsedRealtime() < snoozeUntil) {
            return true
        }
        if (overlayPrefs.isVolumeKeyOnlyWhenPlayingEnabled()) {
            overlayPrefs.ensureDefaultIgnoreList(packageManager)
            if (!hasNonIgnoredPlayback()) {
                return true
            }
        }
        return false
    }

    private fun setOverlayPaused(paused: Boolean, fromUser: Boolean) {
        overlayPrefs.setOverlayPaused(paused)
        if (paused) {
            removeOverlay()
        }
        if (fromUser) {
            updateWatcherNotification()
        }
    }

    private fun showOverlay(stopWhenHidden: Boolean, autoHide: Boolean) {
        if (!canDrawOverlays()) {
            launchPermissionActivity()
            return
        }
        stopAfterHide = stopWhenHidden
        autoHideEnabled = autoHide
        val root = ensureOverlayView()
        val activeCount = populateList()
        if (activeCount == 0) {
            if (root.parent != null) {
                removeOverlay()
            }
            return
        }
        startAutoRefresh()
        if (root.parent == null) {
            try {
                windowManager.addView(root, buildLayoutParams())
            } catch (t: Throwable) {
                diagnosticsStore.recordLastError(
                    "Overlay addView failed: ${t.javaClass.simpleName}: ${t.message ?: "unknown"}"
                )
                handler.removeCallbacks(autoRefreshRunnable)
                Toast.makeText(this, "Overlay failed to show", Toast.LENGTH_SHORT).show()
                return
            }
        }
        diagnosticsStore.recordOverlayShow(lastShowReason, activeCount)
        if (autoHide) {
            scheduleHide()
        } else {
            handler.removeCallbacks(hideRunnable)
        }
    }

    private fun ensureOverlayView(): View {
        overlayView?.let { return it }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpToPx(8), dpToPx(8), dpToPx(8), dpToPx(8))
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
            }
            setOnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_OUTSIDE -> {
                        if (overlayPrefs.isDismissOnOutsideTapEnabled()) {
                            removeOverlay()
                        }
                        return@setOnTouchListener false
                    }
                    MotionEvent.ACTION_DOWN -> {
                        scheduleHideIfEnabled()
                    }
                }
                false
            }
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val title = TextView(this).apply {
            text = "App volumes"
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        applyOverlayTextStyle(title)

        val menuButton = Button(this).apply {
            text = "Menu"
            setOnClickListener { showHeaderMenu(this) }
        }
        applyOverlayTextStyle(menuButton)

        headerRow.addView(title)
        headerRow.addView(menuButton)

        listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        statusView = TextView(this).apply {
            textSize = 12f
            setTextColor(OVERLAY_TEXT)
            setPadding(0, dpToPx(2), 0, dpToPx(2))
            visibility = View.GONE
        }
        applyOverlayTextStyle(statusView!!)

        root.addView(headerRow)
        root.addView(statusView)
        root.addView(listContainer)
        overlayView = root
        return root
    }

    private fun showHeaderMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        val menu = popup.menu
        menu.add(0, MENU_REFRESH, 0, "Refresh")
        val autoRefreshItem = menu.add(0, MENU_AUTO_REFRESH, 1, "Auto refresh").apply {
            isCheckable = true
            isChecked = overlayPrefs.isAutoRefreshEnabled()
        }
        val autoHideItem = menu.add(0, MENU_AUTO_HIDE, 2, "Auto hide").apply {
            isCheckable = true
            isChecked = overlayPrefs.isAutoHideEnabled()
        }
        val outputOnlyItem = menu.add(0, MENU_OUTPUT_ONLY, 3, "Output only").apply {
            isCheckable = true
            isChecked = overlayPrefs.isOutputOnlyEnabled()
        }
        val dismissOutsideItem = menu.add(0, MENU_DISMISS_OUTSIDE, 4, "Dismiss on outside tap").apply {
            isCheckable = true
            isChecked = overlayPrefs.isDismissOnOutsideTapEnabled()
        }
        val pauseItem = menu.add(0, MENU_PAUSE_OVERLAY, 5, "Pause overlay").apply {
            isCheckable = true
            isChecked = overlayPrefs.isOverlayPaused()
        }
        menu.add(0, MENU_BLOCK_FOCUSED, 6, "Block focused")
        menu.add(0, MENU_UNBLOCK_FOCUSED, 7, "Unblock focused")
        menu.add(0, MENU_CLOSE, 8, "Close")
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                MENU_REFRESH -> {
                    activeSignature = buildActiveSignature()
                    populateList()
                    scheduleHideIfEnabled()
                    true
                }
                MENU_AUTO_REFRESH -> {
                    val enabled = !autoRefreshItem.isChecked
                    autoRefreshItem.isChecked = enabled
                    overlayPrefs.setAutoRefreshEnabled(enabled)
                    scheduleHideIfEnabled()
                    true
                }
                MENU_AUTO_HIDE -> {
                    val enabled = !autoHideItem.isChecked
                    autoHideItem.isChecked = enabled
                    overlayPrefs.setAutoHideEnabled(enabled)
                    autoHideEnabled = enabled
                    scheduleHideIfEnabled()
                    true
                }
                MENU_OUTPUT_ONLY -> {
                    val enabled = !outputOnlyItem.isChecked
                    outputOnlyItem.isChecked = enabled
                    overlayPrefs.setOutputOnlyEnabled(enabled)
                    populateList()
                    scheduleHideIfEnabled()
                    true
                }
                MENU_DISMISS_OUTSIDE -> {
                    val enabled = !dismissOutsideItem.isChecked
                    dismissOutsideItem.isChecked = enabled
                    overlayPrefs.setDismissOnOutsideTapEnabled(enabled)
                    true
                }
                MENU_PAUSE_OVERLAY -> {
                    val enabled = !pauseItem.isChecked
                    pauseItem.isChecked = enabled
                    setOverlayPaused(enabled, fromUser = true)
                    true
                }
                MENU_BLOCK_FOCUSED -> {
                    updateFocusedBlockList(block = true)
                    scheduleHideIfEnabled()
                    true
                }
                MENU_UNBLOCK_FOCUSED -> {
                    updateFocusedBlockList(block = false)
                    scheduleHideIfEnabled()
                    true
                }
                MENU_CLOSE -> {
                    removeOverlay()
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    private fun populateList(): Int {
        val container = listContainer ?: return 0
        container.removeAllViews()
        controlsEnabled = SetupStatus.isControlReady(this)
        statusView?.let { status ->
            if (controlsEnabled) {
                status.visibility = View.GONE
            } else {
                status.text = "Controls disabled (open Setup Check)"
                status.visibility = View.VISIBLE
            }
        }
        overlayPrefs.ensureDefaultIgnoreList(packageManager)
        val outputOnly = overlayPrefs.isOutputOnlyEnabled()
        val entries = if (outputOnly) {
            loadActiveEntries().filter { volumeStore.getOutputDevice(it.key) != null }
        } else {
            loadActiveEntries()
        }
        if (entries.isEmpty()) {
            if (shouldShowManualPreview()) {
                container.addView(buildManualPreviewRow())
                statusView?.let { status ->
                    if (controlsEnabled) {
                        status.text = "Test overlay preview. Start audio to show real app controls."
                        status.visibility = View.VISIBLE
                    }
                }
                return 1
            }
            if (overlayView?.parent != null) {
                removeOverlay()
            }
            return 0
        }
        for (entry in entries) {
            container.addView(buildVolumeRow(entry))
        }
        return entries.size
    }

    private fun shouldShowManualPreview(): Boolean {
        return lastShowReason == DiagnosticsStore.OVERLAY_SIGNAL_MANUAL
    }

    private fun loadActiveEntries(): List<AppEntry> {
        overlayPrefs.ensureDefaultIgnoreList(packageManager)
        val entries = PlaybackUtils.buildActivePackageInfo(
            context = this,
            packageManager = packageManager,
            diagnosticsStore = diagnosticsStore,
            overlayPrefs = overlayPrefs,
            filterOverlayIgnore = true,
            includeRootFallback = overlayPrefs.isRootAudioFallbackEnabled()
        )
        return entries.map { entry ->
            AppEntry(
                key = entry.key,
                label = resolveLabel(entry.key.packageName),
                activeCount = entry.sessionCount,
                isRootDetected = entry.isRootDetected
            )
        }.sortedBy { it.label.lowercase() }
    }

    private fun hasNonIgnoredPlayback(): Boolean {
        overlayPrefs.ensureDefaultIgnoreList(packageManager)
        return PlaybackUtils.hasNonIgnoredPlayback(
            context = this,
            packageManager = packageManager,
            overlayPrefs = overlayPrefs,
            diagnosticsStore = diagnosticsStore
        )
    }

    private fun buildVolumeRow(entry: AppEntry): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dpToPx(8), 0, dpToPx(8))
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpToPx(12), dpToPx(10), dpToPx(12), dpToPx(10))
            applyGlass(20f, fill = OVERLAY_GLASS_FILL)
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val iconView = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dpToPx(24), dpToPx(24)).apply {
                marginEnd = dpToPx(6)
            }
            AppIconLoader.loadInto(this@VolumeOverlayService, entry.key.packageName, this)
        }

        val nameView = TextView(this).apply {
            text = entry.label
            textSize = 13f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                showPackageOverviewDialog(entry)
            }
            setOnLongClickListener {
                copyToClipboard(entry.key.packageName)
                true
            }
        }
        applyOverlayTextStyle(nameView)

        val profileView = TextView(this).apply {
            text = ProfileUtils.buildProfileLabel(this@VolumeOverlayService, entry.key.userId)
            textSize = 11f
            visibility = if (entry.key.userId != null) View.VISIBLE else View.GONE
            setPadding(dpToPx(6), 0, 0, 0)
        }
        applyOverlayTextStyle(profileView)

        val countView = TextView(this).apply {
            text = "x${entry.activeCount}"
            textSize = 11f
            setPadding(dpToPx(6), 0, 0, 0)
            visibility = if (entry.activeCount > 1) View.VISIBLE else View.GONE
        }
        applyOverlayTextStyle(countView)

        val outputBadge = TextView(this).apply {
            val output = volumeStore.getOutputDevice(entry.key)
            text = output?.let { "${OutputLabelUtils.shortType(it.type)} ${it.name ?: "Output"}" } ?: "Output"
            textSize = 10f
            setPadding(dpToPx(6), 0, 0, 0)
            visibility = if (output == null) View.GONE else View.VISIBLE
        }
        applyOverlayTextStyle(outputBadge)

        val rootBadge = TextView(this).apply {
            text = "Root"
            textSize = 10f
            setPadding(dpToPx(6), 0, 0, 0)
            visibility = if (entry.isRootDetected) View.VISIBLE else View.GONE
        }
        applyOverlayTextStyle(rootBadge)

        headerRow.addView(iconView)
        headerRow.addView(nameView)
        headerRow.addView(profileView)
        headerRow.addView(countView)
        headerRow.addView(outputBadge)
        headerRow.addView(rootBadge)

        val rowControlsEnabled = controlsEnabled && !entry.isRootDetected
        val stored = volumeStore.getVolume(entry.key) ?: 1f
        // Prefer the last read-back real volume over the stored target so the
        // overlay never silently disagrees with the actual player volume.
        val shownPercent = if (rowControlsEnabled) {
            VolumeUiState.realPercentOrNull(entry.key.storageKey()) ?: (stored * 100).toInt()
        } else {
            (stored * 100).toInt()
        }
        val valueView = TextView(this).apply {
            text = "$shownPercent%"
            textSize = 11f
            setPadding(0, 0, dpToPx(6), 0)
        }
        applyOverlayTextStyle(valueView)

        lateinit var slider: SeekBar
        lateinit var muteButton: ImageButton

        muteButton = ImageButton(this).apply {
            background = null
            // 48dp touch target with padding so the icon keeps its current visual size.
            setPadding(dpToPx(10), dpToPx(10), dpToPx(10), dpToPx(10))
            layoutParams = LinearLayout.LayoutParams(dpToPx(48), dpToPx(48)).apply {
                marginEnd = dpToPx(4)
            }
            isClickable = true
        }

        updateMuteIcon(muteButton, shownPercent / 100f)
        muteButton.setOnClickListener {
            if (!rowControlsEnabled) return@setOnClickListener
            // Decide mute/unmute from the CURRENT real volume (last read-back)
            // and only fall back to the stored target when no read-back exists.
            // The stored target can be out of sync with the real player volume
            // (app/hardware keys/rules change it), which previously made the
            // first tap only overwrite the stored value; the second tap worked.
            val storageKey = entry.key.storageKey()
            val stored = volumeStore.getVolume(entry.key) ?: 1f
            val real = VolumeUiState.realPercentOrNull(storageKey)
            val beforeMuted = (real ?: (stored * 100).toInt()) <= 0
            val targetPercent: Int
            if (!beforeMuted) {
                // Mute: remember the current volume in the shared state, then go to 0.
                VolumeUiState.setLastNonZeroPercent(storageKey, real ?: (stored * 100).toInt())
                targetPercent = 0
            } else {
                // Unmute: restore the shared last non-zero volume (one value for all
                // surfaces), else the stored target, else the previous default.
                targetPercent = VolumeUiState.lastNonZeroPercentOrNull(storageKey)
                    ?: (stored.takeIf { it > 0f } ?: 1f).let { (it * 100).toInt() }
            }
            Log.i(
                TAG_VOL_MUTE,
                "app=${entry.key.packageName} before=${if (beforeMuted) "muted" else "unmuted"} " +
                    "after=${if (targetPercent <= 0) "muted" else "unmuted"} ($targetPercent%)"
            )
            applyVolume(entry, targetPercent, valueView)
            slider.progress = targetPercent
            updateMuteIcon(muteButton, targetPercent / 100f)
            scheduleHideIfEnabled()
        }

        val sliderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val controlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dpToPx(6)
            }
        }
        controlRow.addView(muteButton)
        controlRow.addView(valueView)

        val sliderFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val ticksView = SeekBarTicksView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                dpToPx(12),
                Gravity.CENTER_VERTICAL
            )
        }
        applyCustomMarkers(ticksView, entry.key)

        slider = SeekBar(this).apply {
            max = 100
            progress = shownPercent
            isEnabled = rowControlsEnabled
            minHeight = dpToPx(48)
            progressTintList = ColorStateList.valueOf(OVERLAY_ORANGE)
            thumbTintList = ColorStateList.valueOf(OVERLAY_ORANGE)
            progressBackgroundTintList = ColorStateList.valueOf(OVERLAY_TRACK)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                dpToPx(48),
                Gravity.CENTER_VERTICAL
            )
            withBiggerThumb(1.35f)
            var lastProgress = progress
            var lastChangeTime = SystemClock.elapsedRealtime()
            var ignoreNextProgrammatic = false
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!rowControlsEnabled) return
                    if (!fromUser) {
                        if (ignoreNextProgrammatic) {
                            ignoreNextProgrammatic = false
                        }
                        return
                    }
                    val now = SystemClock.elapsedRealtime()
                    val delta = abs(progress - lastProgress)
                    val timeDelta = now - lastChangeTime
                    lastProgress = progress
                    lastChangeTime = now
                    val snapped = snapToMarker(progress, delta, timeDelta)
                    if (snapped != progress) {
                        ignoreNextProgrammatic = true
                        seekBar?.progress = snapped
                        applyVolume(entry, snapped, valueView)
                        updateMuteIcon(muteButton, snapped / 100f)
                        if (snapped != progress) {
                            seekBar?.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
                        }
                        scheduleHideIfEnabled()
                        return
                    }
                    applyVolume(entry, progress, valueView)
                    updateMuteIcon(muteButton, progress / 100f)
                    scheduleHideIfEnabled()
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {
                    if (!rowControlsEnabled) return
                    VolumeUiState.setTouching(entry.key.storageKey(), true)
                    scheduleHideIfEnabled()
                }

                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    if (!rowControlsEnabled) return
                    VolumeUiState.setTouching(entry.key.storageKey(), false)
                    // Guarantee the exact final value reaches the player even if
                    // the last progress event was coalesced away.
                    PlaybackControllerService.requestReapply(this@VolumeOverlayService)
                    scheduleHideIfEnabled()
                }
            })
            consumeHorizontalDrags()
        }
        ticksView.setPadding(slider.paddingLeft, 0, slider.paddingRight, 0)

        if (!rowControlsEnabled) {
            muteButton.isEnabled = false
            muteButton.alpha = 0.5f
            slider.alpha = 0.6f
            ticksView.alpha = 0.4f
        }

        sliderFrame.addView(ticksView)
        sliderFrame.addView(slider)
        sliderRow.addView(controlRow)
        sliderRow.addView(sliderFrame)

        card.addView(headerRow)
        card.addView(sliderRow)
        row.addView(card)

        return row
    }

    private fun buildManualPreviewRow(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dpToPx(8), 0, dpToPx(8))
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpToPx(12), dpToPx(10), dpToPx(12), dpToPx(10))
            applyGlass(20f, fill = OVERLAY_GLASS_FILL)
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val iconView = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dpToPx(20), dpToPx(20)).apply {
                marginEnd = dpToPx(6)
            }
            setImageResource(android.R.drawable.ic_media_play)
            imageTintList = ColorStateList.valueOf(OVERLAY_TEXT)
        }

        val nameView = TextView(this).apply {
            text = "Test overlay"
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        applyOverlayTextStyle(nameView)

        val badgeView = TextView(this).apply {
            text = "Preview"
            textSize = 10f
            setPadding(dpToPx(6), 0, 0, 0)
        }
        applyOverlayTextStyle(badgeView)

        headerRow.addView(iconView)
        headerRow.addView(nameView)
        headerRow.addView(badgeView)

        val noteView = TextView(this).apply {
            text = "No active audio apps. This is only a visual preview."
            textSize = 11f
            setPadding(0, dpToPx(4), 0, dpToPx(6))
        }
        applyOverlayTextStyle(noteView)

        val sliderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val valueView = TextView(this).apply {
            text = "50%"
            textSize = 11f
            setPadding(0, 0, dpToPx(6), 0)
        }
        applyOverlayTextStyle(valueView)

        val slider = SeekBar(this).apply {
            max = 100
            progress = 50
            isEnabled = false
            progressTintList = ColorStateList.valueOf(OVERLAY_ORANGE)
            thumbTintList = ColorStateList.valueOf(OVERLAY_ORANGE)
            progressBackgroundTintList = ColorStateList.valueOf(OVERLAY_TRACK)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        sliderRow.addView(valueView)
        sliderRow.addView(slider)

        card.addView(headerRow)
        card.addView(noteView)
        card.addView(sliderRow)
        row.addView(card)
        return row
    }

    private fun buildEmptyRow(message: String): View {
        return TextView(this).apply {
            text = message
            textSize = 12f
            setPadding(0, dpToPx(8), 0, dpToPx(8))
        }
    }

    private fun removeOverlay() {
        handler.removeCallbacks(hideRunnable)
        handler.removeCallbacks(autoRefreshRunnable)
        overlayView?.let {
            runCatching { windowManager.removeView(it) }
        }
        if (stopAfterHide && !isWatching) {
            stopAfterHide = false
            stopSelf()
        }
    }

    private fun scheduleHide() {
        handler.removeCallbacks(hideRunnable)
        handler.postDelayed(hideRunnable, AUTO_HIDE_MS)
    }

    private fun scheduleHideIfEnabled() {
        if (!autoHideEnabled) return
        scheduleHide()
    }

    private fun startAutoRefresh() {
        handler.removeCallbacks(autoRefreshRunnable)
        // The AudioPlaybackCallback covers the normal case. This timer is only a
        // fallback for root-audio-fallback sessions, which dumpsys reports without
        // any listener event.
        if (PlaybackUtils.shouldUseRootAudioFallback(this, overlayPrefs)) {
            handler.postDelayed(autoRefreshRunnable, AUTO_REFRESH_MS)
        }
    }

    private fun buildActiveSignature(): String {
        val entries = loadActiveEntries()
        if (entries.isEmpty()) return ""
        return entries.joinToString("|") { entry ->
            val userPart = entry.key.userId?.toString() ?: "x"
            "${entry.key.packageName}@$userPart:${entry.activeCount}"
        }
    }

    private fun currentVolumeSignature(): String {
        val parts = mutableListOf<Int>()
        STREAMS_TO_WATCH.forEach { stream ->
            val volume = runCatching { audioManager.getStreamVolume(stream) }.getOrDefault(0)
            parts.add(volume)
        }
        return parts.joinToString("|")
    }

    private fun snapToMarker(progress: Int, delta: Int, timeDelta: Long): Int {
        if (delta > SNAP_DELTA_MAX || timeDelta < SNAP_TIME_MIN_MS) return progress
        val markers = arrayOf(0, 10, 20, 25, 30, 40, 50, 60, 70, 75, 80, 90, 100)
        val nearest = markers.minByOrNull { abs(it - progress) } ?: progress
        return if (abs(nearest - progress) <= SNAP_THRESHOLD) nearest else progress
    }

    private fun applyVolume(entry: AppEntry, progress: Int, valueView: TextView) {
        val displayProgress = progress.coerceIn(0, 100)
        val volume = displayProgress / 100f
        volumeStore.setVolume(entry.key, volume)
        PlaybackControllerService.requestReapply(this@VolumeOverlayService)
        valueView.text = "$displayProgress%"
        if (volume > 0f) {
            VolumeUiState.setLastNonZeroPercent(entry.key.storageKey(), displayProgress)
        }
    }

    private fun applyCustomMarkers(ticksView: SeekBarTicksView, key: VolumeStore.VolumeKey) {
        val config = volumeStore.getMarkerConfig(key)
        if (config == null) {
            ticksView.setCustomMarkers(emptyList(), emptyList())
            return
        }
        val markers = config.markers.mapNotNull { marker ->
            val percent = marker.percent
            if (percent < 0 || percent > 100) return@mapNotNull null
            SeekBarTicksView.MarkerLine(
                percent / 100f,
                MarkerStyle.resolveMarkerColor(key.packageName, marker.color)
            )
        }
        val segments = config.segments.mapNotNull { segment ->
            if (segment.start == segment.end) return@mapNotNull null
            val start = segment.start.coerceIn(0, 100)
            val end = segment.end.coerceIn(0, 100)
            val (minVal, maxVal) = if (start <= end) start to end else end to start
            SeekBarTicksView.SegmentRect(
                minVal / 100f,
                maxVal / 100f,
                MarkerStyle.resolveSegmentColor(key.packageName, segment.color)
            )
        }
        ticksView.setCustomMarkers(markers, segments)
    }

    private fun applyOverlayTextStyle(textView: TextView) {
        textView.setTextColor(OVERLAY_TEXT)
        textView.setShadowLayer(2f, 0f, 0f, Color.BLACK)
    }

    private fun updateMuteIcon(button: ImageButton, volume: Float) {
        button.setImageResource(
            if (volume <= 0f) android.R.drawable.ic_lock_silent_mode
            else android.R.drawable.ic_lock_silent_mode_off
        )
    }

    private fun resolveLabel(packageName: String): String {
        return try {
            val appInfo = packageManager.getApplicationInfo(packageName, 0)
            packageManager.getApplicationLabel(appInfo).toString()
        } catch (_: Exception) {
            packageName
        }
    }


    private fun copyToClipboard(text: String) {
        val manager = getSystemService(android.content.ClipboardManager::class.java)
        manager.setPrimaryClip(android.content.ClipData.newPlainText("package", text))
        Toast.makeText(this, "Package copied", Toast.LENGTH_SHORT).show()
    }

    private fun showPackageOverviewDialog(entry: AppEntry) {
        val profileLabel = ProfileUtils.buildProfileLabel(this, entry.key.userId)
        val outputLabel = volumeStore.getOutputDevice(entry.key)?.let {
            "${OutputLabelUtils.shortType(it.type)} ${it.name ?: "Output"}"
        } ?: "None"
        val message = buildString {
            append("Package: ${entry.key.packageName}")
            if (entry.key.userId != null) {
                append("\nProfile: ")
                append(profileLabel)
            }
            append("\nActive sessions: ${entry.activeCount}")
            append("\nOutput: $outputLabel")
        }
        showOverlayDialog(
            AlertDialog.Builder(this)
                .setTitle(entry.label)
                .setMessage(message)
                .setPositiveButton("App info") { _, _ ->
                    openAppInfo(entry.key.packageName)
                }
                .setNeutralButton("Ignore") { _, _ ->
                    confirmIgnoreForOverlay(entry)
                }
                .setNegativeButton("Close", null)
        )
    }

    private fun confirmIgnoreForOverlay(entry: AppEntry) {
        val scope = if (entry.key.userId == null) {
            "all profiles"
        } else {
            ProfileUtils.buildProfileLabel(this, entry.key.userId)
        }
        showOverlayDialog(
            AlertDialog.Builder(this)
                .setTitle("Ignore for overlay")
                .setMessage(
                    "Hide ${entry.label} from the overlay for $scope?\n\n" +
                        "The app will stop triggering and appearing in overlay controls."
                )
                .setPositiveButton("Ignore") { _, _ ->
                    val changed = overlayPrefs.addOverlayIgnorePackage(
                        entry.key.packageName,
                        entry.key.userId
                    )
                    if (changed) {
                        activeSignature = buildActiveSignature()
                        populateList()
                        Toast.makeText(this, "Ignored ${entry.label}", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this, "${entry.label} is already ignored", Toast.LENGTH_SHORT).show()
                    }
                }
                .setNegativeButton("Cancel", null)
        )
    }

    private fun openAppInfo(packageName: String) {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { startActivity(intent) }
            .onFailure {
                Toast.makeText(this, "Unable to open app info", Toast.LENGTH_SHORT).show()
            }
    }

    private fun showOverlayDialog(builder: AlertDialog.Builder): AlertDialog {
        val dialog = builder.create()
        val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        dialog.window?.setType(windowType)
        dialog.show()
        return dialog
    }

    private fun updateFocusedBlockList(block: Boolean) {
        if (!foregroundResolver.hasUsageAccess()) {
            Toast.makeText(this, "Usage access required to detect focused app", Toast.LENGTH_SHORT).show()
            return
        }
        val focused = foregroundResolver.getForegroundPackage()
        if (focused.isNullOrBlank()) {
            Toast.makeText(this, "Focused app not available", Toast.LENGTH_SHORT).show()
            return
        }
        val label = resolveLabel(focused)
        val blockList = overlayPrefs.getOverlayFocusBlockList().toMutableSet()
        val changed = if (block) {
            blockList.add(focused)
        } else {
            blockList.remove(focused)
        }
        if (!changed) {
            val status = if (block) "already blocked" else "not blocked"
            Toast.makeText(this, "$label is $status", Toast.LENGTH_SHORT).show()
            return
        }
        overlayPrefs.setOverlayFocusBlockList(blockList)
        val verb = if (block) "Blocked" else "Unblocked"
        Toast.makeText(this, "$verb $label", Toast.LENGTH_SHORT).show()
    }

    private fun buildLayoutParams(): WindowManager.LayoutParams {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dpToPx(32)
            // Liquid glass: blur what is behind the overlay window (API 31+)
            // unless the user enabled "Reduce effects". Some OEMs/ROMs ignore
            // blur-behind for overlay windows, so this is best-effort only.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                !AudioSettingsPrefs(this@VolumeOverlayService).isReduceEffectsEnabled()
            ) {
                runCatching {
                    flags = flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
                    setBlurBehindRadius(dpToPx(24))
                }
            }
        }
    }

    private fun buildNotification(): Notification {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Overlay watcher",
                NotificationManager.IMPORTANCE_LOW
            )
            channel.description = "Shows overlay when volume buttons are pressed"
            manager.createNotificationChannel(channel)
        }
        val paused = overlayPrefs.isOverlayPaused()
        val toggleIntent = Intent(this, VolumeOverlayService::class.java).apply {
            action = ACTION_TOGGLE_PAUSE
        }
        val togglePending = PendingIntent.getService(
            this,
            2,
            toggleIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or pendingIntentImmutable()
        )
        val stopIntent = Intent(this, VolumeOverlayService::class.java).apply {
            action = ACTION_STOP_WATCH
        }
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or pendingIntentImmutable()
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(if (paused) "Overlay paused" else "Overlay on")
            .setContentText(if (paused) "Per-app volume paused" else "Per-app volume")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, if (paused) "Resume" else "Pause", togglePending).build())
            .addAction(Notification.Action.Builder(null, "Stop", stopPending).build())
            .build()
    }

    private fun updateWatcherNotification() {
        if (!isWatching) return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun pendingIntentImmutable(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_IMMUTABLE
        } else {
            0
        }
    }

    private fun canDrawOverlays(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Settings.canDrawOverlays(this)
        } else {
            true
        }
    }

    private fun launchPermissionActivity() {
        val intent = Intent(this, OverlayPermissionActivity::class.java)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(intent)
    }

    private fun dpToPx(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }

    private data class AppEntry(
        val key: VolumeStore.VolumeKey,
        val label: String,
        val activeCount: Int = 0,
        val isRootDetected: Boolean = false,
    )

    companion object {
        const val ACTION_SHOW = "fuck.individualappaudiovolumecontrol.droidvendorssuck.action.SHOW_OVERLAY"
        const val ACTION_START_WATCH = "fuck.individualappaudiovolumecontrol.droidvendorssuck.action.START_OVERLAY_WATCH"
        const val ACTION_STOP_WATCH = "fuck.individualappaudiovolumecontrol.droidvendorssuck.action.STOP_OVERLAY_WATCH"
        const val ACTION_TOGGLE_PAUSE = "fuck.individualappaudiovolumecontrol.droidvendorssuck.action.TOGGLE_OVERLAY_PAUSE"
        const val EXTRA_SHOW_REASON = "fuck.individualappaudiovolumecontrol.droidvendorssuck.extra.OVERLAY_SHOW_REASON"
        const val SHOW_REASON_ACCESSIBILITY = "accessibility"
        private const val TAG_VOL_MUTE = "VolMute"
        private const val CHANNEL_ID = "overlay_watcher"
        private const val NOTIFICATION_ID = 1201
        private const val AUTO_HIDE_MS = 3500L
        // List refresh while a visible overlay is up. Only used as a fallback when
        // the root audio fallback is active (dumpsys entries have no listener API);
        // normal playback changes arrive via AudioPlaybackCallback.
        private const val AUTO_REFRESH_MS = 5000L
        private const val POLL_INTERVAL_MS = 500L
        // Volume-key fallback cadence while nothing is playing: slow re-check so we
        // do not read stream volumes twice a second when the overlay cannot show.
        private const val POLL_IDLE_INTERVAL_MS = 5000L
        private const val VOLUME_MUSIC_SETTING = "volume_music"
        private const val VOLUME_RING_SETTING = "volume_ring"
        private const val VOLUME_ALARM_SETTING = "volume_alarm"
        private const val VOLUME_NOTIFICATION_SETTING = "volume_notification"
        private const val VOLUME_SYSTEM_SETTING = "volume_system"
        private const val VOLUME_VOICE_SETTING = "volume_voice"
        private const val VOLUME_DTMF_SETTING = "volume_dtmf"
        private const val VOLUME_BLUETOOTH_SCO_SETTING = "volume_bluetooth_sco"
        private const val VOLUME_ACCESSIBILITY_SETTING = "volume_accessibility"
        private const val VOLUME_ASSISTANT_SETTING = "volume_assistant"
        private const val VOLUME_CHANGED_ACTION = "android.media.VOLUME_CHANGED_ACTION"
        private const val STREAM_MUTE_CHANGED_ACTION = "android.media.STREAM_MUTE_CHANGED_ACTION"
        private const val MASTER_MUTE_CHANGED_ACTION = "android.media.MASTER_MUTE_CHANGED_ACTION"
        private const val RINGER_MODE_CHANGED_ACTION = "android.media.RINGER_MODE_CHANGED"
        private const val EXTRA_VOLUME_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE"
        private const val SNAP_THRESHOLD = 2
        private const val SNAP_DELTA_MAX = 2
        private const val SNAP_TIME_MIN_MS = 50L
        private val OVERLAY_TEXT = Color.parseColor("#FFFFFF")
        private val OVERLAY_ORANGE = Color.parseColor("#FF6A00")
        private val OVERLAY_TRACK = Color.parseColor("#303030")
        // Dark glass fill for overlay cards: black ~55% alpha so white text keeps
        // WCAG contrast over any backdrop (the old design used solid black).
        private val OVERLAY_GLASS_FILL = Color.argb(0x8C, 0x00, 0x00, 0x00)

        private const val MENU_REFRESH = 1
        private const val MENU_AUTO_REFRESH = 2
        private const val MENU_AUTO_HIDE = 3
        private const val MENU_OUTPUT_ONLY = 4
        private const val MENU_DISMISS_OUTSIDE = 5
        private const val MENU_PAUSE_OVERLAY = 6
        private const val MENU_BLOCK_FOCUSED = 7
        private const val MENU_UNBLOCK_FOCUSED = 8
        private const val MENU_CLOSE = 9

        private val BASE_STREAMS = intArrayOf(
            AudioManager.STREAM_MUSIC,
            AudioManager.STREAM_RING,
            AudioManager.STREAM_ALARM,
            AudioManager.STREAM_NOTIFICATION,
            AudioManager.STREAM_SYSTEM,
            AudioManager.STREAM_VOICE_CALL,
            AudioManager.STREAM_DTMF,
            AudioManager.STREAM_ACCESSIBILITY,
        )

        private val OPTIONAL_STREAMS = listOfNotNull(
            resolveOptionalStream("STREAM_BLUETOOTH_SCO"),
            resolveOptionalStream("STREAM_ASSISTANT"),
        )

        private val STREAMS_TO_WATCH = buildList {
            addAll(BASE_STREAMS.toList())
            addAll(OPTIONAL_STREAMS)
        }.toIntArray()

        private val VOLUME_SETTING_KEYS = listOf(
            VOLUME_MUSIC_SETTING,
            VOLUME_RING_SETTING,
            VOLUME_ALARM_SETTING,
            VOLUME_NOTIFICATION_SETTING,
            VOLUME_SYSTEM_SETTING,
            VOLUME_VOICE_SETTING,
            VOLUME_DTMF_SETTING,
            VOLUME_BLUETOOTH_SCO_SETTING,
            VOLUME_ACCESSIBILITY_SETTING,
            VOLUME_ASSISTANT_SETTING,
        )

        private fun resolveOptionalStream(name: String): Int? {
            return runCatching {
                AudioManager::class.java.getField(name).getInt(null)
            }.getOrNull()
        }
    }

    private fun registerVolumeObservers() {
        val resolver = contentResolver
        val seen = HashSet<Uri>()
        for (key in VOLUME_SETTING_KEYS) {
            Settings.System.getUriFor(key)?.let { uri ->
                if (seen.add(uri)) {
                    resolver.registerContentObserver(uri, false, volumeObserver)
                }
            }
            Settings.Secure.getUriFor(key)?.let { uri ->
                if (seen.add(uri)) {
                    resolver.registerContentObserver(uri, false, volumeObserver)
                }
            }
        }
        // Legacy key to keep older devices covered.
        Settings.System.getUriFor(VOLUME_MUSIC_SETTING)?.let { uri ->
            if (seen.add(uri)) {
                resolver.registerContentObserver(uri, false, volumeObserver)
            }
        }
    }
}
