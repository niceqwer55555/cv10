// SPDX-License-Identifier: BSL-1.0

package org.freedesktop.monado.openxr_runtime

import android.app.Activity
import android.content.Context
import android.graphics.SurfaceTexture
import android.util.Log
import android.view.Surface
import androidx.annotation.Keep
import java.util.concurrent.atomic.AtomicInteger
import org.freedesktop.monado.auxiliary.Cv10PhoneCastDeviceSettings
import org.freedesktop.monado.auxiliary.Cv10PhoneCastExtras
import org.freedesktop.monado.auxiliary.Cv10PhoneCastMediaSettings
import org.freedesktop.monado.auxiliary.Cv10PhoneCastSettings

/**
 * Runs the OpenXR phone-cast giant screen using the same OES external texture pipeline as
 * the 3D launcher. The MediaProjection VirtualDisplay writes into the Surface produced by
 * [Capture.startCapture], and Cv10PhoneCastRenderer submits it as a spatial window.
 */
internal class Cv10PhoneCastRenderer(
    private val activity: Activity,
    private val onSurface: (Surface) -> Unit,
    private val onPhoneTap: (Float, Float) -> Unit,
    private val onExit: () -> Unit,
    private val onFinished: (String?) -> Unit,
) {
    private val state = CastState()
    private val capture = Capture()
    private var captureWidth = 1080
    private var captureHeight = 1920

    /** Dynamic aspect (from CinemaPlayer / PcDesktopClient) for non-phone content sources. */
    @Volatile private var mediaAspect = 0f
    fun setMediaAspect(aspect: Float) {
        mediaAspect = aspect
    }

    fun start(captureWidth: Int, captureHeight: Int, captureDpi: Int) {
        this.captureWidth = captureWidth
        this.captureHeight = captureHeight
        state.captureWidth = captureWidth
        state.captureHeight = captureHeight
        Thread({
            val failure = try {
                System.loadLibrary("cv10-spatial-launcher")
                val context = activity.applicationContext
                val manifest = Cv10BundledRuntime.manifestPath(context, "cv10-pocket-runtime.json")
                nativeRun(activity, context, state, capture, manifest, captureWidth, captureHeight)
            } catch (error: LinkageError) {
                Log.e(TAG, "OpenXR phone-cast library unavailable", error)
                error.message ?: error.toString()
            } finally {
                runCatching { onExit() }
            }
            activity.runOnUiThread { onFinished(capture.failure ?: failure) }
        }, "Cv10PhoneCastRenderer").start()
    }

    /** Update capture dimensions after a portrait/landscape rotation (PULSAR resizePhoneVirtualDisplay). */
    fun resizeCapture(width: Int, height: Int) {
        captureWidth = width
        captureHeight = height
        state.captureWidth = width
        state.captureHeight = height
        capture.resize(width, height)
    }

    fun stop() {
        state.stop = true
    }

    fun recenter() {
        state.recenter()
    }

    @Keep
    private external fun nativeRun(
        activity: Activity,
        context: Context,
        state: CastState,
        capture: Capture,
        runtimeManifest: String?,
        captureWidth: Int,
        captureHeight: Int,
    ): String?

    /** JNI-readable state, mirrored from Cv10PhoneCastSettings. */
    @Keep
    private inner class CastState {
        private val recenterCount = AtomicInteger()

        @Volatile var captureWidth = 1080
        @Volatile var captureHeight = 1920

        @Volatile var stop = false
        @Volatile var ready = false
            private set

        fun updateReady(ready: Boolean) {
            this.ready = ready
        }

        fun shouldStop(): Boolean = stop
        fun takePanel(): android.graphics.Bitmap? = null
        fun recenterGeneration(): Int = recenterCount.get()
        fun pointerTarget(x: Float, y: Float): Boolean = true
        fun pointerClick(x: Float, y: Float) = phoneCastClick(x, y)
        fun controllerBack() = onExit()
        fun controlMode(): Int = 0
        fun phoneCastClick(u: Float, v: Float) = onPhoneTap(u, v)

        fun castWidthMeters(): Float = Cv10PhoneCastExtras.effectiveWidth(activity)
        fun castDistanceMeters(): Float = Cv10PhoneCastExtras.effectiveDistance(activity)
        fun castCurvature(): Float = Cv10PhoneCastSettings.curvature(activity)
        fun castPitchDegrees(): Float = Cv10PhoneCastSettings.pitch(activity)
        fun castFollowHead(): Boolean = Cv10PhoneCastSettings.followHead(activity)
        fun castSwapEyes(): Boolean = Cv10PhoneCastSettings.swapEyes(activity)
        fun castClickEnabled(): Boolean = Cv10PhoneCastSettings.clickEnabled(activity)
        fun castStereoMode(): Int = Cv10PhoneCastSettings.stereoMode(activity)
        fun castLockMode(): Int = Cv10PhoneCastSettings.lockMode(activity)
        fun castDeviceMode(): Int = Cv10PhoneCastDeviceSettings.resolvedMode(
            activity, android.os.Build.MANUFACTURER, android.os.Build.BRAND)

        // PULSAR optical enhancements (FSR 1.0 sharpness, local AI SR, 2D-to-3D depth,
        // FSRCNNX-style AI SR, subpixel direction, depth interpolation and color presets).
        fun castSharpness(): Float = Cv10PhoneCastMediaSettings.sharpness(activity) / 100f
        fun castLocalSr(): Boolean = Cv10PhoneCastMediaSettings.localSr(activity)
        fun castDepthMode(): Int = Cv10PhoneCastMediaSettings.depthMode(activity)
        fun castAiSr(): Boolean = Cv10PhoneCastMediaSettings.aiSr(activity)
        fun castSubpixelDirection(): Int = Cv10PhoneCastMediaSettings.subpixelDirection(activity)
        fun castDepthInterp(): Int = Cv10PhoneCastMediaSettings.depthInterp(activity)
        fun castColorPreset(): Int = Cv10PhoneCastMediaSettings.colorPreset(activity)

        /** Active UV crop rect [offX, offY, scaleX, scaleY] from the Huawei/non-Huawei profile. */
        fun castSourceRect(): FloatArray {
            if (Cv10PhoneCastMediaSettings.source(activity) != Cv10PhoneCastMediaSettings.SOURCE_PHONE) {
                val aspect = if (mediaAspect > 0f) mediaAspect else captureWidth.toFloat() / captureHeight.toFloat()
                val rect = Cv10PhoneCastMediaSettings.stereoSourceRect(
                    Cv10PhoneCastMediaSettings.cinemaStereoMode(activity),
                    aspect, Cv10PhoneCastSettings.swapEyes(activity))
                return floatArrayOf(rect[0], rect[1], rect[2], rect[3])
            }
            val rect = Cv10PhoneCastDeviceSettings.activeSourceRect(
                activity, captureWidth, captureHeight,
                android.os.Build.MANUFACTURER, android.os.Build.BRAND)
            return floatArrayOf(rect[0], rect[1], rect[2], rect[3])
        }

        /** Display aspect of the projected window after stereo / 16:9 crop. */
        fun castAspect(): Float {
            if (Cv10PhoneCastMediaSettings.source(activity) != Cv10PhoneCastMediaSettings.SOURCE_PHONE) {
                val aspect = if (mediaAspect > 0f) mediaAspect else captureWidth.toFloat() / captureHeight.toFloat()
                return Cv10PhoneCastMediaSettings.stereoSourceRect(
                    Cv10PhoneCastMediaSettings.cinemaStereoMode(activity),
                    aspect, Cv10PhoneCastSettings.swapEyes(activity))[4]
            }
            val rect = Cv10PhoneCastDeviceSettings.activeSourceRect(
                activity, captureWidth, captureHeight,
                android.os.Build.MANUFACTURER, android.os.Build.BRAND)
            return rect[4]
        }

        fun recenter() {
            recenterCount.incrementAndGet()
        }
    }

    /** Owns the OES SurfaceTexture fed by MediaProjection.createVirtualDisplay. */
    @Keep
    private inner class Capture {
        private var texture: SurfaceTexture? = null
        private var surface: Surface? = null
        private var lastTimestamp = 0L
        var failure: String? = null
            private set

        fun startCapture(textureName: Int, width: Int, height: Int): Boolean {
            return try {
                val current = SurfaceTexture(textureName)
                current.setDefaultBufferSize(width, height)
                val output = Surface(current)
                texture = current
                startStreamCapture(output, 0)
            } catch (error: RuntimeException) {
                Log.e(TAG, "Cannot create phone cast capture surface", error)
                failure = error.message ?: error.toString()
                false
            }
        }

        fun resize(width: Int, height: Int) {
            texture?.setDefaultBufferSize(width, height)
        }

        fun startStreamCapture(output: Surface, focusEyeSize: Int): Boolean {
            if (!output.isValid) {
                output.release()
                return false
            }
            surface = output
            activity.runOnUiThread { if (!state.stop && output.isValid) onSurface(output) }
            return true
        }

        fun updateCapture(transform: FloatArray, poseTime: LongArray?, rotations: FloatArray?): Long {
            val current = texture ?: return 0L
            val timestamp: Long
            try {
                current.updateTexImage()
                timestamp = current.timestamp
                if (timestamp == 0L || timestamp == lastTimestamp) return timestamp
                current.getTransformMatrix(transform)
            } catch (error: RuntimeException) {
                if (!state.stop) {
                    Log.e(TAG, "Cannot read the phone cast capture surface", error)
                    failure = error.message ?: error.toString()
                    state.stop = true
                }
                return 0L
            }
            return latchCaptureTimestamp(timestamp)
        }

        fun latchCaptureTimestamp(timestamp: Long, poseTime: LongArray? = null, rotations: FloatArray? = null): Long {
            if (timestamp == 0L || timestamp == lastTimestamp) return timestamp
            lastTimestamp = timestamp
            poseTime?.set(0, 0L)
            return timestamp
        }

        fun stopCapture() {
            lastTimestamp = 0L
            surface?.release()
            surface = null
            texture?.release()
            texture = null
        }
    }

    private companion object {
        const val TAG = "Cv10PhoneCastRenderer"
    }
}
