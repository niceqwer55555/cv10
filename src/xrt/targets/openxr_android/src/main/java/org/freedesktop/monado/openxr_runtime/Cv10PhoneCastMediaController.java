// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.openxr_runtime;

import android.content.Context;
import android.net.Uri;
import android.view.Surface;
import android.util.Log;

import org.freedesktop.monado.auxiliary.Cv10PhoneCastMediaSettings;
import org.freedesktop.monado.auxiliary.Cv10PhoneCastSettings;

import java.util.Map;

import dev.pulsar.home.CinemaPlayer;
import dev.pulsar.home.LanMediaHub;
import dev.pulsar.home.LanServerConfig;
import dev.pulsar.home.LanStreamProxy;
import dev.pulsar.home.PcDesktopClient;

/**
 * Bridges PULSAR-Home's cinema / LAN / cloud / PC-desktop content subsystems into CV10's
 * built-in "手机投屏" spatial window. All sources render into the same OES external-texture
 * {@link Surface} produced by {@link Cv10PhoneCastRenderer}, so they inherit the curved giant
 * screen, 6DoF stabilization and mutual-exclusive controller/gaze pointer from the launcher.
 */
public final class Cv10PhoneCastMediaController {
    private static final String TAG = "Cv10PhoneCastMedia";

    interface Listener {
        void onStatus(String message);
        void onAspect(float aspect);
    }

    private final Context context;
    private final Listener listener;
    private final CinemaPlayer cinema;
    private final LanStreamProxy proxy = new LanStreamProxy();
    private final PcDesktopClient pcDesktop = new PcDesktopClient();
    private Surface boundSurface;
    private float lastAspect = 16.0f / 9.0f;

    Cv10PhoneCastMediaController(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
        this.cinema = new CinemaPlayer(this.context);
    }

    /** Attach the OES surface once the native launcher has created it. */
    synchronized void attachSurface(Surface surface) {
        boundSurface = surface;
        try {
            proxy.ensureStarted();
        } catch (Exception error) {
            Log.w(TAG, "Cannot start LAN stream proxy", error);
        }
    }

    float lastAspect() {
        return lastAspect;
    }

    CinemaPlayer cinema() {
        return cinema;
    }

    LanStreamProxy proxy() {
        return proxy;
    }

    PcDesktopClient pcDesktop() {
        return pcDesktop;
    }

    private final CinemaPlayer.Callback cinemaCallback = new CinemaPlayer.Callback() {
        @Override
        public void onVideoAspect(float aspect) {
            if (aspect > 0.1f) {
                lastAspect = aspect;
                listener.onAspect(aspect);
            }
        }

        @Override
        public void onState(String msg) {
            listener.onStatus(msg);
        }

        @Override
        public void onCompleted() {
            listener.onStatus("播放结束");
        }
    };

    /** Play a local cinema file (URI from SAF / file picker) into the spatial window. */
    synchronized void playLocal(Uri uri, int stereoMode) {
        if (boundSurface == null || uri == null) return;
        cinema.open(uri, boundSurface, stereoMode, cinemaCallback);
    }

    /** Play a direct http/https/rtsp/hls URL (network stream or cloud resolved link). */
    synchronized void playUrl(String url, int stereoMode) {
        if (boundSurface == null || url == null || url.trim().isEmpty()) return;
        cinema.openUrl(url.trim(), boundSurface, stereoMode, cinemaCallback);
    }

    /** Play a LAN server media item through the local HTTP Range proxy. */
    synchronized void playLanItem(LanServerConfig server, LanServerConfig.MediaItem item, int stereoMode) {
        if (boundSurface == null || server == null || item == null) return;
        try {
            String url = LanMediaHub.resolvePlayableUrl(proxy, server, item);
            String key = LanMediaHub.buildResumeKey(server, item);
            cinema.openUrl(url, null, key, boundSurface, stereoMode, cinemaCallback);
        } catch (Exception error) {
            Log.w(TAG, "Cannot play LAN item", error);
            listener.onStatus("无法播放: " + error.getMessage());
        }
    }

    /** Play an arbitrary URL with custom headers (e.g. cloud drive direct link + auth). */
    synchronized void playUrlWithHeaders(String url, Map<String, String> headers, int stereoMode) {
        if (boundSurface == null || url == null) return;
        cinema.openUrl(url, headers, url, boundSurface, stereoMode, cinemaCallback);
    }

    /** Connect to a PC desktop H.264 stream server; MediaCodec decodes into the OES surface. */
    synchronized void connectPcDesktop(String host, int port) {
        if (boundSurface == null || host == null || host.trim().isEmpty()) return;
        cinema.stop();
        pcDesktop.connect(host.trim(), port, boundSurface, new PcDesktopClient.Listener() {
            @Override
            public void onConnected(int w, int h) {
                if (w > 0 && h > 0) {
                    lastAspect = (float) w / h;
                    listener.onAspect(lastAspect);
                }
            }

            @Override
            public void onStatus(String msg) {
                listener.onStatus(msg);
            }
        });
    }

    /** Forward a spatial pointer tap for the active media source. */
    void onTap(float u, float v) {
        int source = Cv10PhoneCastMediaSettings.source(context);
        if (source == Cv10PhoneCastMediaSettings.SOURCE_PC_DESKTOP) {
            // Center tap = left click; two-finger style long hold maps to scroll elsewhere.
            pcDesktop.sendPointer(2, u, v, 0);
        } else if (source == Cv10PhoneCastMediaSettings.SOURCE_CINEMA ||
                   source == Cv10PhoneCastMediaSettings.SOURCE_NETWORK) {
            // Tap left third = rewind, right third = forward, center = play/pause.
            if (u < 0.33f) {
                cinema.seekDeltaMs(-10_000);
            } else if (u > 0.67f) {
                cinema.seekDeltaMs(10_000);
            } else {
                cinema.togglePlayPause();
            }
        }
    }

    /** Stop all media producers; safe to call repeatedly. */
    synchronized void stop() {
        cinema.stop();
        pcDesktop.disconnect();
        proxy.stop();
        boundSurface = null;
    }

    static int effectiveStereoMode(Context context) {
        return Cv10PhoneCastMediaSettings.cinemaStereoMode(context);
    }

    static float effectiveAspect(Context context, float fallback) {
        return fallback > 0.0f ? fallback : Cv10PhoneCastSettings.DEFAULT_WIDTH /
                Cv10PhoneCastSettings.DEFAULT_DISTANCE;
    }
}
