// SPDX-License-Identifier: BSL-1.0

package org.freedesktop.monado.openxr_runtime

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.SystemClock
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import org.freedesktop.monado.auxiliary.Cv10HuaweiGuide
import org.freedesktop.monado.auxiliary.Cv10PhoneCastDeviceSettings
import org.freedesktop.monado.auxiliary.Cv10PhoneCastExtras
import org.freedesktop.monado.auxiliary.Cv10PhoneCastMediaSettings
import org.freedesktop.monado.auxiliary.Cv10PhoneCastSettings

/**
 * Built-in "手机投屏" (Phone Cast), merging PULSAR's MediaProjection giant-screen window into
 * the CV10 launcher. The phone screen is captured to an OES texture and rendered by the
 * OpenXR spatial launcher as a curved window; controller / gaze taps are injected back into
 * the phone through [Cv10PhoneCastAccessibilityService].
 */
class Cv10PhoneCastActivity : Activity(), Cv10PhoneCastMediaUi.Host {
    private val requestProjection = 1001
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var renderer: Cv10PhoneCastRenderer? = null
    private var pendingSurface: Surface? = null
    private var mediaController: Cv10PhoneCastMediaController? = null
    private lateinit var mediaUi: Cv10PhoneCastMediaUi
    private var casting = false
    private var captureWidth = 1080
    private var captureHeight = 1920
    private var captureDpi = 320

    private lateinit var statusView: TextView
    private lateinit var deviceStateView: TextView
    private lateinit var deviceButtons: Array<Button>
    private lateinit var crop169Check: CheckBox
    private lateinit var castButton: Button
    private lateinit var homeButton: Button
    private var resumed = false
    private var displayListenerRegistered = false
    private lateinit var theaterButton: Button
    private lateinit var dimButton: Button
    private var dimOverlayView: View? = null
    private var dimEnabledUptimeMs = 0L
    private lateinit var controls: LinearLayout
    private var widthSlider: CastSlider? = null
    private var distanceSlider: CastSlider? = null
    private var curvatureSlider: CastSlider? = null
    private var pitchSlider: CastSlider? = null
    private var swapEyesCheck: CheckBox? = null
    private val mainHandler = Handler()
    private var displayManager: DisplayManager? = null
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) {
                mainHandler.post { resizeVirtualDisplayIfNeeded() }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        displayManager = getSystemService(DisplayManager::class.java)
        val scroll = ScrollView(this)
        controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.TOP
            setPadding(36, 28, 36, 36)
        }
        scroll.addView(controls)
        setContentView(scroll)
        activeInstance = this
        mediaUi = Cv10PhoneCastMediaUi(this, this)
        buildUi()
        if (intent.getBooleanExtra(EXTRA_AUTO_START, false)) {
            mainHandler.post { onStartCast() }
        }
    }

    // ---- Cv10PhoneCastMediaUi.Host ----
    override fun onSourceChanged(source: Int) {
        if (source == Cv10PhoneCastMediaSettings.SOURCE_PHONE) {
            mediaController?.stop()
        }
    }

    override fun onStartCast() {
        if (casting) return
        if (Cv10PhoneCastMediaSettings.source(this) == Cv10PhoneCastMediaSettings.SOURCE_PHONE) {
            requestProjection()
        } else {
            startMediaOnlyCast()
        }
    }

    override fun onStopCast() = stopCast()

    override fun isCasting(): Boolean = casting

    override fun controller(): Cv10PhoneCastMediaController? = mediaController

    private fun buildUi() {
        title(getString(R.string.cv10_phone_cast_title))
        if (Cv10HuaweiGuide.isHuaweiDevice()) {
            button(R.string.cv10_huawei_guide_open_in_cast) {
                Cv10HuaweiGuideDialog.show(this, false) { onStartCast() }
            }
        }
        statusView = TextView(this).apply {
            textSize = 15f
            setTextColor(Color.rgb(220, 232, 245))
            text = getString(R.string.cv10_phone_cast_intro)
        }
        add(statusView)

        castButton = Button(this).apply {
            text = getString(R.string.cv10_phone_cast_start)
            setOnClickListener {
                if (casting) stopCast() else onStartCast()
            }
        }
        add(castButton)

        // Leave the control panel for the phone home screen without stopping the cast:
        // MediaProjection keeps mirroring whatever is on screen until the user stops it.
        homeButton = Button(this).apply {
            text = getString(R.string.cv10_phone_cast_go_home)
            setOnClickListener { moveTaskToBack(true) }
        }
        add(homeButton)

        button(R.string.cv10_phone_cast_recenter) { renderer?.recenter() }
        button(R.string.cv10_phone_cast_enable_click) { openAccessibilitySettings() }

        // PULSAR phone-cast extras: one-tap giant screen & ultra-dim power saving.
        theaterButton = Button(this).apply {
            setOnClickListener {
                Cv10PhoneCastExtras.setTheaterMode(this@Cv10PhoneCastActivity,
                    !Cv10PhoneCastExtras.theaterMode(this@Cv10PhoneCastActivity))
                refreshExtras()
            }
        }
        add(theaterButton)
        dimButton = Button(this).apply {
            setOnClickListener { toggleUltraDim() }
        }
        add(dimButton)
        addCheck(R.string.cv10_phone_cast_auto_stereo, Cv10PhoneCastExtras.autoStereo(this)) {
            Cv10PhoneCastExtras.setAutoStereo(this, it)
        }
        button(R.string.cv10_phone_cast_system_gestures) { showSystemGestureControls() }
        refreshExtras()

        add(TextView(this).apply {
            text = getString(R.string.cv10_phone_cast_size)
            textSize = 14f
            setPadding(0, 18, 0, 4)
            setTextColor(Color.rgb(160, 185, 210))
        })
        widthSlider = addSlider(R.string.cv10_phone_cast_width, 0.85f,
            Cv10PhoneCastSettings.MAX_WIDTH, Cv10PhoneCastSettings.width(this)) {
            Cv10PhoneCastSettings.setWidth(this, it)
        }
        distanceSlider = addSlider(R.string.cv10_phone_cast_distance, 1.2f,
            Cv10PhoneCastSettings.MAX_DISTANCE, Cv10PhoneCastSettings.distance(this)) {
            Cv10PhoneCastSettings.setDistance(this, it)
        }
        curvatureSlider = addSlider(R.string.cv10_phone_cast_curvature, 0f, 1f,
            Cv10PhoneCastSettings.curvature(this)) {
            Cv10PhoneCastSettings.setCurvature(this, it)
        }
        pitchSlider = addSlider(R.string.cv10_phone_cast_pitch, -60f, 60f,
            Cv10PhoneCastSettings.pitch(this)) {
            Cv10PhoneCastSettings.setPitch(this, it)
        }

        swapEyesCheck = CheckBox(this).apply {
            text = getString(R.string.cv10_phone_cast_swap_eyes)
            isChecked = Cv10PhoneCastSettings.swapEyes(this@Cv10PhoneCastActivity)
            setTextColor(Color.rgb(215, 228, 242))
            setOnCheckedChangeListener { _, checked ->
                Cv10PhoneCastSettings.setSwapEyes(this@Cv10PhoneCastActivity, checked)
            }
        }.also { add(it) }

        // Huawei / non-Huawei phone source adaptation (PULSAR).
        add(TextView(this).apply {
            text = getString(R.string.cv10_phone_cast_device_title)
            textSize = 14f
            setPadding(0, 18, 0, 4)
            setTextColor(Color.rgb(160, 185, 210))
        })
        val deviceRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val deviceLabels = intArrayOf(
            R.string.cv10_phone_cast_device_auto,
            R.string.cv10_phone_cast_device_huawei,
            R.string.cv10_phone_cast_device_non_huawei,
        )
        deviceButtons = Array(3) { index ->
            Button(this).apply {
                text = getString(deviceLabels[index])
                textSize = 12f
                setOnClickListener {
                    Cv10PhoneCastDeviceSettings.setMode(this@Cv10PhoneCastActivity, index)
                    Cv10PhoneCastDeviceSettings.setCrop169Setting(
                        this@Cv10PhoneCastActivity, Cv10PhoneCastDeviceSettings.CROP_FOLLOW_DEVICE)
                    refreshDeviceState()
                }
            }.also { deviceRow.addView(it, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)) }
        }
        add(deviceRow)
        deviceStateView = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.rgb(215, 228, 242))
        }
        add(deviceStateView)
        crop169Check = CheckBox(this).apply {
            text = getString(R.string.cv10_phone_cast_crop169)
            setTextColor(Color.rgb(215, 228, 242))
            setOnCheckedChangeListener { _, checked ->
                Cv10PhoneCastDeviceSettings.setCrop169Setting(this@Cv10PhoneCastActivity, if (checked) 1 else 0)
                refreshDeviceState()
            }
        }
        add(crop169Check)

        add(TextView(this).apply {
            text = getString(R.string.cv10_phone_cast_stereo_title)
            textSize = 14f
            setPadding(0, 18, 0, 4)
            setTextColor(Color.rgb(160, 185, 210))
        })
        val stereoLabels = intArrayOf(
            R.string.cv10_phone_cast_stereo_2d,
            R.string.cv10_phone_cast_stereo_half_sbs,
            R.string.cv10_phone_cast_stereo_full_sbs,
            R.string.cv10_phone_cast_stereo_half_ou,
            R.string.cv10_phone_cast_stereo_full_ou,
        )
        val stereoRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (mode in 0..4) {
            Button(this).apply {
                text = getString(stereoLabels[mode])
                textSize = 11f
                setOnClickListener {
                    val previous = Cv10PhoneCastSettings.stereoMode(this@Cv10PhoneCastActivity)
                    if (previous == mode) return@setOnClickListener
                    // PULSAR 72a400c: remember flat and stereoscopic display settings separately.
                    Cv10PhoneCastSettings.setWidthFor(
                        this@Cv10PhoneCastActivity, previous, Cv10PhoneCastSettings.width(this@Cv10PhoneCastActivity))
                    Cv10PhoneCastSettings.setDistanceFor(
                        this@Cv10PhoneCastActivity, previous, Cv10PhoneCastSettings.distance(this@Cv10PhoneCastActivity))
                    Cv10PhoneCastSettings.setCurvatureFor(
                        this@Cv10PhoneCastActivity, previous, Cv10PhoneCastSettings.curvature(this@Cv10PhoneCastActivity))
                    Cv10PhoneCastSettings.setPitchFor(
                        this@Cv10PhoneCastActivity, previous, Cv10PhoneCastSettings.pitch(this@Cv10PhoneCastActivity))
                    Cv10PhoneCastSettings.setSwapEyesFor(
                        this@Cv10PhoneCastActivity, previous, Cv10PhoneCastSettings.swapEyes(this@Cv10PhoneCastActivity))
                    Cv10PhoneCastSettings.setStereoMode(this@Cv10PhoneCastActivity, mode)
                    applyDisplayGroup()
                }
            }.also { stereoRow.addView(it, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)) }
        }
        add(stereoRow)

        mediaUi.build(controls)
        refreshDeviceState()
    }

    private fun refreshExtras() {
        if (!::theaterButton.isInitialized || !::dimButton.isInitialized) return
        theaterButton.setText(
            if (Cv10PhoneCastExtras.theaterMode(this))
                R.string.cv10_phone_cast_theater_on
            else R.string.cv10_phone_cast_theater_off)
        dimButton.setText(
            if (dimOverlayView != null)
                R.string.cv10_phone_cast_dim_on
            else R.string.cv10_phone_cast_dim_off)
    }

    /** PULSAR ultra-dim power saving: 0.001 brightness overlay, dismissed on physical touch. */
    private fun toggleUltraDim() {
        if (dimOverlayView != null) {
            setUltraDim(false)
            return
        }
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) {
            Toast.makeText(this, R.string.cv10_phone_cast_dim_permission, Toast.LENGTH_LONG).show()
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
            } catch (error: Exception) {
                Log.w(TAG, "Cannot open overlay permission settings", error)
            }
            return
        }
        setUltraDim(true)
    }

    private fun setUltraDim(enable: Boolean) {
        val wm = getSystemService(WindowManager::class.java)
        if (!enable) {
            dimOverlayView?.let { runCatching { wm.removeViewImmediate(it) } }
            dimOverlayView = null
            Cv10PhoneCastExtras.setUltraDim(this, false)
            refreshExtras()
            return
        }
        if (wm == null || dimOverlayView != null) return
        val overlay = View(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setOnTouchListener { _, event ->
                val action = event.actionMasked
                if (action == MotionEvent.ACTION_OUTSIDE || action == MotionEvent.ACTION_DOWN) {
                    // Ignore the enabling tap (500 ms) and injected accessibility gestures.
                    if (SystemClock.uptimeMillis() - dimEnabledUptimeMs >= 500L &&
                        !Cv10PhoneCastAccessibilityService.isSyntheticGestureActive()) {
                        setUltraDim(false)
                        Toast.makeText(this@Cv10PhoneCastActivity,
                            R.string.cv10_phone_cast_dim_touch_restore, Toast.LENGTH_SHORT).show()
                    }
                }
                false
            }
        }
        val type = if (Build.VERSION.SDK_INT >= 26)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else WindowManager.LayoutParams.TYPE_PHONE
        val lp = WindowManager.LayoutParams(1, 1, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.START
            screenBrightness = 0.001f
            alpha = 0.0f
        }
        try {
            wm.addView(overlay, lp)
            dimOverlayView = overlay
            dimEnabledUptimeMs = SystemClock.uptimeMillis()
            Cv10PhoneCastExtras.setUltraDim(this, true)
        } catch (error: Exception) {
            Log.w(TAG, "Cannot enable ultra-dim overlay", error)
            Toast.makeText(this, R.string.cv10_phone_cast_dim_failed, Toast.LENGTH_SHORT).show()
        }
        refreshExtras()
    }

    /** PULSAR VrAccessibilityService system gestures: back / home / recents / vertical swipe. */
    private fun showSystemGestureControls() {
        val service = Cv10PhoneCastAccessibilityService.getInstance()
        if (service == null) {
            openAccessibilitySettings()
            return
        }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun gestureButton(label: String, action: () -> Unit) {
            Button(this).apply {
                text = label
                textSize = 12f
                setOnClickListener { action() }
            }.also { row.addView(it, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)) }
        }
        gestureButton(getString(R.string.cv10_phone_cast_gesture_back)) { service.actionBack() }
        gestureButton(getString(R.string.cv10_phone_cast_gesture_home)) { service.actionHome() }
        gestureButton(getString(R.string.cv10_phone_cast_gesture_recents)) { service.actionRecents() }
        gestureButton(getString(R.string.cv10_phone_cast_gesture_swipe_up)) {
            service.swipeNormalized(0.5f, 0.8f, 0.5f, 0.2f, 300L)
        }
        add(row)
    }

    private fun refreshDeviceState() {
        if (!::deviceStateView.isInitialized) return
        val manufacturer = Build.MANUFACTURER
        val brand = Build.BRAND
        val mode = Cv10PhoneCastDeviceSettings.mode(this)
        val resolved = Cv10PhoneCastDeviceSettings.resolvedMode(mode, manufacturer, brand)
        val detected = getString(
            if (Cv10PhoneCastDeviceSettings.isHuaweiBrand(manufacturer, brand))
                R.string.cv10_phone_cast_device_detected_huawei
            else R.string.cv10_phone_cast_device_detected_other)
        val maxEdge = if (resolved == Cv10PhoneCastDeviceSettings.MODE_HUAWEI)
            Cv10PhoneCastDeviceSettings.MAX_EDGE_HUAWEI
        else Cv10PhoneCastDeviceSettings.MAX_EDGE_NON_HUAWEI
        val crop = Cv10PhoneCastDeviceSettings.crop169(this, manufacturer, brand)
        deviceStateView.text = getString(R.string.cv10_phone_cast_device_status,
            detected, maxEdge, getString(if (crop) android.R.string.ok else R.string.cv10_alt_control_off))
        crop169Check.isChecked = crop
        for (index in deviceButtons.indices) {
            val selected = mode == index
            deviceButtons[index].isSelected = selected
            deviceButtons[index].setTextColor(
                if (selected) Color.rgb(255, 255, 255) else Color.rgb(150, 170, 195))
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_AUTO_START, false) && !casting) {
            mainHandler.post { onStartCast() }
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        refreshDeviceState()
        refreshExtras()
        registerDisplayListener()
    }

    override fun onPause() {
        resumed = false
        // Keep following rotation while casting continues in the background (home screen / apps).
        if (!casting) unregisterDisplayListener()
        super.onPause()
    }

    private fun registerDisplayListener() {
        if (displayListenerRegistered) return
        displayManager?.registerDisplayListener(displayListener, mainHandler)
        displayListenerRegistered = true
    }

    private fun unregisterDisplayListener() {
        if (!displayListenerRegistered) return
        runCatching { displayManager?.unregisterDisplayListener(displayListener) }
        displayListenerRegistered = false
    }

    private fun title(text: String) {
        add(TextView(this).apply {
            this.text = text
            textSize = 22f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 12)
        })
    }

    private fun add(view: View) {
        controls.addView(view, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = 10 })
    }

    private fun button(labelRes: Int, action: () -> Unit) {
        add(Button(this).apply {
            text = getString(labelRes)
            setOnClickListener { action() }
        })
    }

    private inner class CastSlider(
        val label: TextView,
        val bar: SeekBar,
        val labelRes: Int,
        val minValue: Float,
        val maxValue: Float,
    ) {
        fun display(v: Float) {
            label.text = "${getString(labelRes)}: ${format(v)}"
            bar.progress = ((v - minValue) / (maxValue - minValue) * 1000).toInt().coerceIn(0, 1000)
        }
    }

    private fun addSlider(
        labelRes: Int,
        minValue: Float,
        maxValue: Float,
        initial: Float,
        onChange: (Float) -> Unit,
    ): CastSlider {
        val label = TextView(this).apply {
            text = "${getString(labelRes)}: ${format(initial)}"
            textSize = 14f
            setTextColor(Color.rgb(215, 228, 242))
        }
        add(label)
        val slider = SeekBar(this).apply {
            max = 1000
            progress = ((initial - minValue) / (maxValue - minValue) * 1000).toInt().coerceIn(0, 1000)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val v = minValue + (maxValue - minValue) * value / 1000f
                    label.text = "${getString(labelRes)}: ${format(v)}"
                    onChange(v)
                }
                override fun onStartTrackingTouch(bar: SeekBar) {}
                override fun onStopTrackingTouch(bar: SeekBar) {}
            })
        }
        add(slider)
        return CastSlider(label, slider, labelRes, minValue, maxValue)
    }

    /** Refresh the window sliders after switching between flat and stereoscopic display groups. */
    private fun applyDisplayGroup() {
        widthSlider?.display(Cv10PhoneCastSettings.width(this))
        distanceSlider?.display(Cv10PhoneCastSettings.distance(this))
        curvatureSlider?.display(Cv10PhoneCastSettings.curvature(this))
        pitchSlider?.display(Cv10PhoneCastSettings.pitch(this))
        swapEyesCheck?.isChecked = Cv10PhoneCastSettings.swapEyes(this)
    }

    private fun format(v: Float): String = String.format(java.util.Locale.US, "%.2f", v)

    private fun addCheck(labelRes: Int, initial: Boolean, onChange: (Boolean) -> Unit) {
        add(CheckBox(this).apply {
            text = getString(labelRes)
            isChecked = initial
            setTextColor(Color.rgb(215, 228, 242))
            setOnCheckedChangeListener { _, checked -> onChange(checked) }
        })
    }

    /** Target capture spec for the current physical display orientation (Huawei / non-Huawei). */
    private fun targetCaptureSpec(): IntArray {
        val metrics = DisplayMetrics()
        val display: Display? = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)
        val srcW: Int
        val srcH: Int
        val srcDpi: Int
        if (display != null) {
            val size = android.graphics.Point()
            display.getRealSize(size)
            display.getRealMetrics(metrics)
            srcW = size.x.coerceAtLeast(480)
            srcH = size.y.coerceAtLeast(480)
            srcDpi = metrics.densityDpi.coerceAtLeast(160)
        } else {
            val dm = resources.displayMetrics
            srcW = dm.widthPixels.coerceAtLeast(480)
            srcH = dm.heightPixels.coerceAtLeast(480)
            srcDpi = dm.densityDpi.coerceAtLeast(160)
        }
        val resolved = Cv10PhoneCastDeviceSettings.resolvedMode(
            this, Build.MANUFACTURER, Build.BRAND)
        return Cv10PhoneCastDeviceSettings.computeCaptureSpec(srcW, srcH, srcDpi, resolved)
    }

    private fun computeCaptureSpec() {
        val spec = targetCaptureSpec()
        captureWidth = spec[0]
        captureHeight = spec[1]
        captureDpi = spec[2]
    }

    private fun requestProjection() {
        if (packageManager.checkPermission(
                android.Manifest.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION,
                packageName,
            ) == PackageManager.PERMISSION_DENIED && android.os.Build.VERSION.SDK_INT >= 34
        ) {
            Toast.makeText(this, R.string.cv10_phone_cast_permission_missing, Toast.LENGTH_LONG).show()
        }
        // Bring up the mediaProjection-type foreground service before the consent dialog so
        // ActivityManager has registered it by the time getMediaProjection() runs (PULSAR flow).
        Cv10PhoneCastProjectionService.prepare(this)
        val manager = getSystemService(MediaProjectionManager::class.java)
        startActivityForResult(manager.createScreenCaptureIntent(), requestProjection)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != requestProjection) {
            mediaUi.onActivityResult(requestCode, resultCode, data)
            return
        }
        if (resultCode != RESULT_OK || data == null) {
            Cv10PhoneCastProjectionService.stop(this)
            statusView.setText(R.string.cv10_phone_cast_cancelled)
            return
        }
        startCast(resultCode, data)
    }

    /** Start the spatial window for a non-phone media source without MediaProjection consent. */
    private fun startMediaOnlyCast() {
        if (casting) return
        launchRenderer(null)
    }

    private fun startCast(resultCode: Int, data: Intent) {
        // The foreground service was prepared before the consent dialog; do not stop it here
        // (that would race with startForegroundService's 5-second requirement).
        casting = true
        statusView.setText(R.string.cv10_phone_cast_waiting)
        Cv10PhoneCastProjectionService.start(this, resultCode, data)
    }

    /** Called by [Cv10PhoneCastProjectionService] once the projection is approved and started. */
    internal fun continueStartCast(mp: MediaProjection) {
        if (isDestroyed || isFinishing) {
            runCatching { mp.stop() }
            return
        }
        projection = mp
        launchRenderer(mp)
    }

    private fun launchRenderer(mp: MediaProjection?) {
        computeCaptureSpec()
        casting = true
        registerDisplayListener()
        Cv10HuaweiGuide.setCasting(this, true)
        castButton.setText(R.string.cv10_phone_cast_stop)
        statusView.setText(R.string.cv10_phone_cast_waiting)

        val displayName = getString(R.string.cv10_phone_cast_virtual_display)
        if (Cv10PhoneCastExtras.autoStereo(this)) {
            val detected = Cv10PhoneCastExtras.detectStereoFromName(displayName)
            if (detected >= 0) Cv10PhoneCastSettings.setStereoMode(this, detected)
        }
        mediaController = Cv10PhoneCastMediaController(this, object : Cv10PhoneCastMediaController.Listener {
            override fun onStatus(message: String) {
                runOnUiThread { mediaUi.status(message) }
            }
            override fun onAspect(aspect: Float) {
                runOnUiThread { renderer?.setMediaAspect(aspect) }
            }
        })
        renderer = Cv10PhoneCastRenderer(
            activity = this,
            onSurface = { surface ->
                pendingSurface = surface
                val source = Cv10PhoneCastMediaSettings.source(this)
                mediaController?.attachSurface(surface)
                if (source == Cv10PhoneCastMediaSettings.SOURCE_PHONE && mp != null) {
                    attachVirtualDisplay(mp, surface, displayName)
                } else {
                    statusView.setText(R.string.cv10_phone_cast_running)
                }
            },
            onPhoneTap = { u, v ->
                val source = Cv10PhoneCastMediaSettings.source(this)
                if (source == Cv10PhoneCastMediaSettings.SOURCE_PHONE) {
                    if (Cv10PhoneCastSettings.clickEnabled(this)) {
                        val rawAspect = captureWidth.toFloat() / captureHeight.toFloat()
                        val resolved = Cv10PhoneCastDeviceSettings.resolvedMode(
                            this, Build.MANUFACTURER, Build.BRAND)
                        val rect = Cv10PhoneCastDeviceSettings.sourceRect(
                            rawAspect, Cv10PhoneCastSettings.stereoMode(this),
                            Cv10PhoneCastDeviceSettings.crop169(this, Build.MANUFACTURER, Build.BRAND),
                            Cv10PhoneCastSettings.swapEyes(this), resolved)
                        val mapped = Cv10PhoneCastDeviceSettings.mapWindowUv(u, v, rect)
                        Cv10PhoneCastAccessibilityService.getInstance()?.tapNormalized(mapped[0], mapped[1])
                    }
                } else if (Cv10PhoneCastSettings.clickEnabled(this)) {
                    mediaController?.onTap(u, v)
                }
            },
            onExit = { runOnUiThread { stopCast() } },
            onFinished = { error ->
                casting = false
                castButton.setText(R.string.cv10_phone_cast_start)
                statusView.text = if (error == null) getString(R.string.cv10_phone_cast_stopped)
                                  else getString(R.string.cv10_phone_cast_error, error)
                stopCast()
            },
        )
        renderer?.start(captureWidth, captureHeight, captureDpi)
    }

    private fun attachVirtualDisplay(mp: MediaProjection, surface: Surface, name: String) {
        if (virtualDisplay != null) return
        virtualDisplay = mp.createVirtualDisplay(
            name,
            captureWidth,
            captureHeight,
            captureDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            surface,
            null,
            null,
        )
        statusView.setText(R.string.cv10_phone_cast_running)
    }

    /** Follow portrait/landscape rotation like PULSAR's resizePhoneVirtualDisplayIfNeeded. */
    private fun resizeVirtualDisplayIfNeeded() {
        val vd = virtualDisplay ?: return
        val mp = projection ?: return
        val activeRenderer = renderer ?: return
        val spec = targetCaptureSpec()
        if (spec[0] == captureWidth && spec[1] == captureHeight && spec[2] == captureDpi) return
        captureWidth = spec[0]
        captureHeight = spec[1]
        captureDpi = spec[2]
        activeRenderer.resizeCapture(captureWidth, captureHeight)
        try {
            vd.resize(captureWidth, captureHeight, captureDpi)
        } catch (error: Exception) {
            Log.w(TAG, "Cannot resize VirtualDisplay, recreating", error)
            runCatching { vd.release() }
            virtualDisplay = null
            pendingSurface?.let { attachVirtualDisplay(mp, it, getString(R.string.cv10_phone_cast_virtual_display)) }
        }
    }

    private fun stopCast() {
        casting = false
        if (!resumed) unregisterDisplayListener()
        if (dimOverlayView != null) setUltraDim(false)
        Cv10HuaweiGuide.setCasting(this, false)
        mediaController?.stop()
        mediaController = null
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { projection?.stop() }
        projection = null
        Cv10PhoneCastProjectionService.stop(this)
        renderer?.stop()
        renderer = null
        pendingSurface = null
        castButton.setText(R.string.cv10_phone_cast_start)
        if (statusView.text.isBlank()) statusView.setText(R.string.cv10_phone_cast_stopped)
    }

    private fun openAccessibilitySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (error: Exception) {
            Log.w(TAG, "Cannot open accessibility settings", error)
            Toast.makeText(this, R.string.cv10_phone_cast_accessibility_missing, Toast.LENGTH_LONG).show()
        }
    }

    override fun onDestroy() {
        // Only an explicit user exit (Back / finish) stops the cast. A background Activity
        // destruction must not tear down a running cast: the foreground service keeps the
        // MediaProjection alive, and the session can still be stopped from its notification.
        if (isFinishing || !casting) {
            if (activeInstance === this) activeInstance = null
            unregisterDisplayListener()
            stopCast()
        }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "Cv10PhoneCastActivity"
        const val EXTRA_AUTO_START = "cv10_phone_cast_auto_start"
        private var activeInstance: Cv10PhoneCastActivity? = null

        @JvmStatic
        fun onProjectionReady(mp: MediaProjection) {
            val activity = activeInstance
            if (activity == null) {
                runCatching { mp.stop() }
                return
            }
            activity.runOnUiThread { activity.continueStartCast(mp) }
        }

        @JvmStatic
        fun onProjectionStopped() {
            val activity = activeInstance ?: return
            activity.runOnUiThread { activity.stopCast() }
        }

        @JvmStatic
        fun onProjectionFailed(error: Throwable) {
            Log.w(TAG, "MediaProjection foreground service failed", error)
            val activity = activeInstance ?: return
            activity.runOnUiThread {
                activity.casting = false
                activity.statusView.setText(R.string.cv10_phone_cast_failed)
            }
        }
    }
}
