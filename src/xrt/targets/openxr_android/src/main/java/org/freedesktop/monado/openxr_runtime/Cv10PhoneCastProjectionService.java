// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.openxr_runtime;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import androidx.annotation.RequiresApi;

/**
 * Owns the user-approved MediaProjection for Phone Cast inside a foreground service of type
 * {@link ServiceInfo#FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION}.
 *
 * <p>Android 11+ (and Huawei/HarmonyOS builds that backport the check) rejects
 * {@link MediaProjectionManager#getMediaProjection(int, Intent)} unless the calling process already
 * has an active foreground service of type {@code mediaProjection}. To guarantee that
 * ActivityManager has registered the foreground service before the projection is requested, the
 * service is started ({@link #prepare(Context)}) before the system consent dialog is shown, and
 * {@code getMediaProjection()} is posted to the main looper after a short delay once consent is
 * granted. This mirrors the proven {@code VrHostService.startPhoneProjection()} flow in PULSAR.
 */
@RequiresApi(Build.VERSION_CODES.Q)
public final class Cv10PhoneCastProjectionService extends Service {
    static final String ACTION_PREPARE = "org.freedesktop.monado.cv10.PHONE_CAST_PREPARE";
    static final String ACTION_START = "org.freedesktop.monado.cv10.PHONE_CAST_START";
    static final String ACTION_STOP = "org.freedesktop.monado.cv10.PHONE_CAST_STOP";
    static final String EXTRA_RESULT_CODE = "result_code";
    static final String EXTRA_CONSENT = "consent";
    private static final String CHANNEL = "cv10_phone_cast";
    private static final int NOTIFICATION = 7611;
    private static final String TAG = "Cv10PhoneCastProjection";
    private static final long PROJECTION_DELAY_MS = 150;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private MediaProjection projection;
    private boolean foregroundReady;
    private int pendingResultCode;
    private Intent pendingConsent;

    private final Runnable obtainProjectionTask = this::obtainProjection;

    private final MediaProjection.Callback callback = new MediaProjection.Callback() {
        @Override public void onStop() {
            Log.w(TAG, "MediaProjection.Callback.onStop");
            Cv10PhoneCastActivity.onProjectionStopped();
            stopSelf();
        }
    };

    /** Bring the mediaProjection-type foreground service up before requesting user consent. */
    static void prepare(Context context) {
        Intent intent = new Intent(context, Cv10PhoneCastProjectionService.class)
                .setAction(ACTION_PREPARE);
        context.startForegroundService(intent);
    }

    /** Obtain the approved MediaProjection now that the service is already in the foreground. */
    static void start(Context context, int resultCode, Intent consent) {
        Intent intent = new Intent(context, Cv10PhoneCastProjectionService.class)
                .setAction(ACTION_START)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_CONSENT, consent);
        context.startService(intent);
    }

    static void stop(Context context) {
        Intent intent = new Intent(context, Cv10PhoneCastProjectionService.class)
                .setAction(ACTION_STOP);
        context.startService(intent);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_STOP : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            releaseProjection();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        // Satisfy startForegroundService()'s 5-second requirement on the first command, and
        // re-assert the mediaProjection foreground service right before getMediaProjection()
        // (PULSAR's VrHostService.startPhoneProjection() does the same). On Android 11 the
        // consent dialog can invalidate the earlier prepare() foreground state.
        if (!foregroundReady || ACTION_START.equals(action)) {
            startForegroundTyped();
            foregroundReady = true;
        }
        if (ACTION_START.equals(action)) {
            releaseProjection();
            pendingResultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0);
            pendingConsent = Build.VERSION.SDK_INT >= 33
                    ? intent.getParcelableExtra(EXTRA_CONSENT, Intent.class)
                    : intent.getParcelableExtra(EXTRA_CONSENT);
            // Defer getMediaProjection() so ActivityManager has finished registering this
            // service as FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION before MediaProjectionManager
            // validates the caller.
            mainHandler.removeCallbacks(obtainProjectionTask);
            mainHandler.postDelayed(obtainProjectionTask, PROJECTION_DELAY_MS);
        }
        return START_NOT_STICKY;
    }

    private void obtainProjection() {
        if (projection != null || pendingConsent == null) return;
        try {
            MediaProjectionManager manager = getSystemService(MediaProjectionManager.class);
            projection = manager.getMediaProjection(pendingResultCode, pendingConsent);
            if (projection == null) throw new IllegalStateException("MediaProjection unavailable");
            projection.registerCallback(callback, mainHandler);
            Log.i(TAG, "obtainProjection OK -> onProjectionReady");
            Cv10PhoneCastActivity.onProjectionReady(projection);
        } catch (RuntimeException error) {
            Log.w(TAG, "Media projection failed", error);
            Cv10PhoneCastActivity.onProjectionFailed(error);
            releaseProjection();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        } finally {
            pendingConsent = null;
        }
    }

    private void startForegroundTyped() {
        Notification n = notification();
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                startForeground(NOTIFICATION, n,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
                return;
            } catch (Throwable t) {
                Log.w(TAG, "startForeground(MEDIA_PROJECTION) failed", t);
            }
        }
        startForeground(NOTIFICATION, n);
    }

    private Notification notification() {
        NotificationManager notifications = getSystemService(NotificationManager.class);
        notifications.createNotificationChannel(new NotificationChannel(CHANNEL,
                getString(R.string.cv10_phone_cast_title), NotificationManager.IMPORTANCE_LOW));
        Intent stop = new Intent(this, getClass()).setAction(ACTION_STOP);
        PendingIntent action = PendingIntent.getService(this, 0, stop, PendingIntent.FLAG_IMMUTABLE);
        // Tapping the notification returns to the cast panel without stopping the cast (also
        // works while the panel is in the background showing the phone home screen).
        Intent open = new Intent(this, Cv10PhoneCastActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP |
                        Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent content = PendingIntent.getActivity(this, 1, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle(getString(R.string.cv10_phone_cast_title))
                .setContentText(getString(R.string.cv10_phone_cast_running))
                .setContentIntent(content)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, getText(R.string.cv10_phone_cast_stop), action).build())
                .build();
    }

    private void releaseProjection() {
        mainHandler.removeCallbacks(obtainProjectionTask);
        pendingConsent = null;
        if (projection != null) {
            projection.unregisterCallback(callback);
            try {
                projection.stop();
            } catch (RuntimeException ignored) {
                // Projection may already be stopped by the system.
            }
            projection = null;
        }
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onDestroy() {
        releaseProjection();
        super.onDestroy();
    }
}
