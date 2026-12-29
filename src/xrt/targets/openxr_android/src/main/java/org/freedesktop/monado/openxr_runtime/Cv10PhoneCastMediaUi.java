// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.openxr_runtime;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import org.freedesktop.monado.auxiliary.Cv10PhoneCastMediaSettings;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import dev.pulsar.home.CloudAccountConfig;
import dev.pulsar.home.LanMediaHub;
import dev.pulsar.home.LanScanner;
import dev.pulsar.home.LanServerConfig;
import dev.pulsar.home.QrCodeBitmap;

/**
 * Lightweight native UI for the four PULSAR content subsystems folded into CV10's "手机投屏":
 * local cinema, LAN (SMB/WebDAV/DLNA/FTP), cloud drive / network URL, and PC desktop streaming,
 * plus PULSAR optical enhancements (FSR sharpness, local SR, 2D-to-3D depth).
 *
 * <p>Upstream PULSAR-Home's CinemaControlsUi / LanBrowserUi / CloudBrowserUi are tightly bound to
 * its standalone VrHostService and MainActivity; this UI keeps the same backend clients while
 * fitting CV10's in-runtime cast activity.
 */
final class Cv10PhoneCastMediaUi {
    private static final int REQUEST_PICK_VIDEO = 2101;
    private static final int REQUEST_PICK_SRT = 2102;

    interface Host {
        void onSourceChanged(int source);
        void onStartCast();
        void onStopCast();
        boolean isCasting();
        Cv10PhoneCastMediaController controller();
    }

    private final Activity activity;
    private final Host host;
    private final Handler main = new Handler(Looper.getMainLooper());
    private TextView statusText;

    Cv10PhoneCastMediaUi(Activity activity, Host host) {
        this.activity = activity;
        this.host = host;
    }

    void build(LinearLayout root) {
        header(root, "内容源（PULSAR 手机投屏）");
        statusText = new TextView(activity);
        statusText.setTextSize(14f);
        statusText.setTextColor(android.graphics.Color.rgb(215, 228, 242));
        root.addView(statusText);

        row(root,
            new String[]{"手机画面", "影院播放", "局域网/云盘", "PC 桌面"},
            new Runnable[]{
                () -> selectSource(Cv10PhoneCastMediaSettings.SOURCE_PHONE),
                () -> selectSource(Cv10PhoneCastMediaSettings.SOURCE_CINEMA),
                () -> selectSource(Cv10PhoneCastMediaSettings.SOURCE_NETWORK),
                () -> selectSource(Cv10PhoneCastMediaSettings.SOURCE_PC_DESKTOP),
            },
            Cv10PhoneCastMediaSettings.source(activity));

        header(root, "画质增强（PULSAR 光学）");
        SeekBar sharpness = new SeekBar(activity);
        sharpness.setMax(100);
        sharpness.setProgress((int) Cv10PhoneCastMediaSettings.sharpness(activity));
        TextView sharpLabel = new TextView(activity);
        sharpLabel.setTextSize(13f);
        sharpLabel.setTextColor(android.graphics.Color.rgb(215, 228, 242));
        sharpLabel.setText("FSR 锐度: " + sharpness.getProgress() + "%");
        root.addView(sharpLabel);
        sharpness.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                if (!fromUser) return;
                Cv10PhoneCastMediaSettings.setSharpness(activity, value);
                sharpLabel.setText("FSR 锐度: " + value + "%");
            }
            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) {}
        });
        root.addView(sharpness);

        CheckBox localSr = new CheckBox(activity);
        localSr.setText("局部 AI 超分（PULSAR local_sr）");
        localSr.setChecked(Cv10PhoneCastMediaSettings.localSr(activity));
        localSr.setOnCheckedChangeListener((b, checked) ->
            Cv10PhoneCastMediaSettings.setLocalSr(activity, checked));
        root.addView(localSr);

        CheckBox aiSr = new CheckBox(activity);
        aiSr.setText("AI 超分（PULSAR FSRCNNX 多尺度细节）");
        aiSr.setChecked(Cv10PhoneCastMediaSettings.aiSr(activity));
        aiSr.setOnCheckedChangeListener((b, checked) ->
            Cv10PhoneCastMediaSettings.setAiSr(activity, checked));
        root.addView(aiSr);

        row(root,
            new String[]{"子像素: 关", "子像素: X+", "子像素: X-", "子像素: Y+", "子像素: Y-", "子像素: CV10 分眼"},
            new Runnable[]{
                () -> Cv10PhoneCastMediaSettings.setSubpixelDirection(activity, 0),
                () -> Cv10PhoneCastMediaSettings.setSubpixelDirection(activity, 1),
                () -> Cv10PhoneCastMediaSettings.setSubpixelDirection(activity, -1),
                () -> Cv10PhoneCastMediaSettings.setSubpixelDirection(activity, 2),
                () -> Cv10PhoneCastMediaSettings.setSubpixelDirection(activity, -2),
                () -> Cv10PhoneCastMediaSettings.setSubpixelDirection(
                    activity, Cv10PhoneCastMediaSettings.SUBPIXEL_CV10_EYES),
            },
            subpixelIndex(Cv10PhoneCastMediaSettings.subpixelDirection(activity)));

        row(root,
            new String[]{"深度: 关", "深度: 轻量", "深度: 增强"},
            new Runnable[]{
                () -> Cv10PhoneCastMediaSettings.setDepthMode(activity, Cv10PhoneCastMediaSettings.DEPTH_OFF),
                () -> Cv10PhoneCastMediaSettings.setDepthMode(activity, Cv10PhoneCastMediaSettings.DEPTH_GLES),
                () -> Cv10PhoneCastMediaSettings.setDepthMode(activity, Cv10PhoneCastMediaSettings.DEPTH_MNN),
            },
            Cv10PhoneCastMediaSettings.depthMode(activity));

        row(root,
            new String[]{"深度插值: 关", "运动跟随", "轮廓贴边", "融合"},
            new Runnable[]{
                () -> Cv10PhoneCastMediaSettings.setDepthInterp(activity, Cv10PhoneCastMediaSettings.DEPTH_INTERP_OFF),
                () -> Cv10PhoneCastMediaSettings.setDepthInterp(activity, Cv10PhoneCastMediaSettings.DEPTH_INTERP_MOTION),
                () -> Cv10PhoneCastMediaSettings.setDepthInterp(activity, Cv10PhoneCastMediaSettings.DEPTH_INTERP_EDGE),
                () -> Cv10PhoneCastMediaSettings.setDepthInterp(activity, Cv10PhoneCastMediaSettings.DEPTH_INTERP_BLEND),
            },
            Cv10PhoneCastMediaSettings.depthInterp(activity));

        row(root,
            new String[]{"色彩: 原色", "色彩: 暖色", "色彩: 冷色"},
            new Runnable[]{
                () -> Cv10PhoneCastMediaSettings.setColorPreset(activity, Cv10PhoneCastMediaSettings.COLOR_ORIGINAL),
                () -> Cv10PhoneCastMediaSettings.setColorPreset(activity, Cv10PhoneCastMediaSettings.COLOR_WARM),
                () -> Cv10PhoneCastMediaSettings.setColorPreset(activity, Cv10PhoneCastMediaSettings.COLOR_COOL),
            },
            Cv10PhoneCastMediaSettings.colorPreset(activity));

        header(root, "内容控制");
        smallButton(root, "播放/暂停", () -> togglePlayback());
        smallButton(root, "快退 10s", () -> seek(-10_000));
        smallButton(root, "快进 10s", () -> seek(10_000));
        smallButton(root, "立体模式", this::chooseStereoMode);
        smallButton(root, "字幕", this::chooseSubtitle);
        smallButton(root, "音轨/EQ", this::chooseAudio);

        header(root, "影院 / 网络 / PC 桌面");
        smallButton(root, "选择本地视频", () -> {
            Cv10PhoneCastMediaSettings.setSource(activity, Cv10PhoneCastMediaSettings.SOURCE_CINEMA);
            host.onSourceChanged(Cv10PhoneCastMediaSettings.SOURCE_CINEMA);
            ensureCasting();
            Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            pick.addCategory(Intent.CATEGORY_OPENABLE);
            pick.setType("video/*");
            activity.startActivityForResult(pick, REQUEST_PICK_VIDEO);
        });
        smallButton(root, "输入网络 / 云盘地址", this::openNetworkUrlDialog);
        smallButton(root, "局域网服务器", this::openLanDialog);
        smallButton(root, "云盘账号", this::openCloudDialog);
        smallButton(root, "PC 桌面串流", this::openPcDesktopDialog);
    }

    void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        Cv10PhoneCastMediaController controller = host.controller();
        if (controller == null) return;
        if (requestCode == REQUEST_PICK_VIDEO) {
            try {
                activity.grantUriPermission(activity.getPackageName(), uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                activity.getContentResolver().takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) {}
            controller.playLocal(uri, Cv10PhoneCastMediaSettings.cinemaStereoMode(activity));
            status("已打开本地视频");
        } else if (requestCode == REQUEST_PICK_SRT) {
            try {
                controller.cinema().loadExternalSrt(uri);
                status("已加载外挂字幕");
            } catch (Exception error) {
                status("字幕加载失败: " + error.getMessage());
            }
        }
    }

    private void selectSource(int source) {
        Cv10PhoneCastMediaSettings.setSource(activity, source);
        host.onSourceChanged(source);
        if (source == Cv10PhoneCastMediaSettings.SOURCE_PHONE) {
            status("已切换：手机画面（MediaProjection）");
        } else {
            ensureCasting();
            status("已切换：" + sourceLabel(source) + "，请选择内容");
        }
    }

    private void ensureCasting() {
        if (!host.isCasting()) host.onStartCast();
    }

    private static String sourceLabel(int source) {
        switch (source) {
            case Cv10PhoneCastMediaSettings.SOURCE_CINEMA: return "影院播放";
            case Cv10PhoneCastMediaSettings.SOURCE_NETWORK: return "局域网/云盘";
            case Cv10PhoneCastMediaSettings.SOURCE_PC_DESKTOP: return "PC 桌面";
            default: return "手机画面";
        }
    }

    private void togglePlayback() {
        Cv10PhoneCastMediaController c = host.controller();
        if (c == null) return;
        c.cinema().togglePlayPause();
    }

    private void seek(int deltaMs) {
        Cv10PhoneCastMediaController c = host.controller();
        if (c == null) return;
        c.cinema().seekDeltaMs(deltaMs);
    }

    private void chooseStereoMode() {
        String[] labels = {"2D", "半宽左右3D", "全宽左右3D", "半高上下3D", "全高上下3D"};
        int current = Cv10PhoneCastMediaSettings.cinemaStereoMode(activity);
        new AlertDialog.Builder(activity).setTitle("影院/网络立体模式")
            .setSingleChoiceItems(labels, current, (d, which) -> {
                Cv10PhoneCastMediaSettings.setCinemaStereoMode(activity, which);
                d.dismiss();
                status("立体模式: " + labels[which]);
            }).show();
    }

    private void chooseSubtitle() {
        Cv10PhoneCastMediaController c = host.controller();
        if (c == null) return;
        String[] options = {
            c.cinema().isSubtitlesEnabled() ? "关闭字幕" : "开启字幕",
            "加载外挂 .srt", "字幕 +2s", "字幕 -2s", "切换双语字幕", "切换字幕大小",
        };
        new AlertDialog.Builder(activity).setTitle("字幕").setItems(options, (d, which) -> {
            switch (which) {
                case 0: c.cinema().toggleSubtitles(); break;
                case 1: {
                    Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    pick.addCategory(Intent.CATEGORY_OPENABLE);
                    pick.setType("*/*");
                    activity.startActivityForResult(pick, REQUEST_PICK_SRT);
                    break;
                }
                case 2: c.cinema().adjustSubtitleDelayMs(2000); break;
                case 3: c.cinema().adjustSubtitleDelayMs(-2000); break;
                case 4: c.cinema().cycleBilingualMode(); break;
                case 5: c.cinema().cycleSubtitleScale(); break;
            }
        }).show();
    }

    private void chooseAudio() {
        Cv10PhoneCastMediaController c = host.controller();
        if (c == null) return;
        String[] options = {
            "切换音轨: " + c.cinema().getAudioTrackSummary(),
            "音效: " + c.cinema().getEqPresetName(),
            "倍速: " + c.cinema().getPlaybackSpeed() + "x",
            "音频延时 +100ms", "音频延时 -100ms",
        };
        new AlertDialog.Builder(activity).setTitle("音轨 / 音效 / 倍速")
            .setItems(options, (d, which) -> {
                switch (which) {
                    case 0: c.cinema().cycleAudioTrack(); break;
                    case 1: c.cinema().cycleEqPreset(); break;
                    case 2: c.cinema().cyclePlaybackSpeed(); break;
                    case 3: c.cinema().adjustAudioDelayMs(100); break;
                    case 4: c.cinema().adjustAudioDelayMs(-100); break;
                }
                status(c.cinema().getMediaInfoSummary());
            }).show();
    }

    private void openNetworkUrlDialog() {
        EditText input = new EditText(activity);
        input.setHint("http://、https://、rtsp:// 或 .m3u8");
        List<LanServerConfig.StreamEntry> history = LanServerConfig.Store.loadStreams(activity);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(5, history.size()); i++) {
            sb.append(history.get(i).name).append(" — ").append(history.get(i).url).append('\n');
        }
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.addView(input);
        if (sb.length() > 0) {
            TextView recent = new TextView(activity);
            recent.setText("最近播放:\n" + sb);
            recent.setTextSize(12f);
            box.addView(recent);
        }
        new AlertDialog.Builder(activity).setTitle("网络 / 云盘直链")
            .setView(box)
            .setPositiveButton("播放", (d, w) -> {
                String url = input.getText().toString().trim();
                if (url.isEmpty()) return;
                Cv10PhoneCastMediaSettings.setSource(activity, Cv10PhoneCastMediaSettings.SOURCE_NETWORK);
                host.onSourceChanged(Cv10PhoneCastMediaSettings.SOURCE_NETWORK);
                ensureCasting();
                LanServerConfig.Store.recordStream(activity, url, url);
                Cv10PhoneCastMediaController c = host.controller();
                if (c != null) c.playUrl(url, Cv10PhoneCastMediaSettings.cinemaStereoMode(activity));
                status("正在播放网络流");
            }).setNegativeButton("取消", null).show();
    }

    private void openPcDesktopDialog() {
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        EditText hostEdit = new EditText(activity);
        hostEdit.setHint("电脑 IP（需运行 pc_stream_server.py）");
        hostEdit.setText(Cv10PhoneCastMediaSettings.pcHost(activity));
        EditText portEdit = new EditText(activity);
        portEdit.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        portEdit.setText(String.valueOf(Cv10PhoneCastMediaSettings.pcPort(activity)));
        box.addView(hostEdit);
        box.addView(portEdit);
        new AlertDialog.Builder(activity).setTitle("PC 桌面串流")
            .setView(box)
            .setPositiveButton("连接", (d, w) -> {
                String h = hostEdit.getText().toString().trim();
                int port = Cv10PhoneCastMediaSettings.clampPort(
                    parseInt(portEdit.getText().toString(), Cv10PhoneCastMediaSettings.DEFAULT_PC_PORT));
                if (h.isEmpty()) return;
                Cv10PhoneCastMediaSettings.setPcHost(activity, h);
                Cv10PhoneCastMediaSettings.setPcPort(activity, port);
                Cv10PhoneCastMediaSettings.setSource(activity, Cv10PhoneCastMediaSettings.SOURCE_PC_DESKTOP);
                host.onSourceChanged(Cv10PhoneCastMediaSettings.SOURCE_PC_DESKTOP);
                ensureCasting();
                Cv10PhoneCastMediaController c = host.controller();
                if (c != null) c.connectPcDesktop(h, port);
            })
            .setNeutralButton("断开", (d, w) -> {
                Cv10PhoneCastMediaController c = host.controller();
                if (c != null) c.pcDesktop().disconnect();
                status("已断开 PC 桌面");
            })
            .setNegativeButton("取消", null).show();
    }

    private void openLanDialog() {
        List<LanServerConfig> servers = LanServerConfig.Store.loadServers(activity);
        List<String> labels = new ArrayList<>();
        for (LanServerConfig s : servers) labels.add(s.displayTitle());
        labels.add("＋ 添加 SMB / WebDAV / FTP / DLNA 服务器");
        labels.add("🔍 扫描局域网 DLNA 设备");
        new AlertDialog.Builder(activity).setTitle("局域网媒体服务器")
            .setItems(labels.toArray(new String[0]), (d, which) -> {
                if (which < servers.size()) {
                    browseLanServer(servers.get(which), "");
                } else if (which == servers.size()) {
                    openAddLanServerDialog();
                } else {
                    scanDlna();
                }
            }).show();
    }

    private void openAddLanServerDialog() {
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        EditText proto = new EditText(activity);
        proto.setText(LanServerConfig.PROTO_SMB);
        EditText hostEdit = new EditText(activity);
        hostEdit.setHint("主机 IP / 地址");
        EditText share = new EditText(activity);
        share.setHint("共享名或路径（可留空）");
        EditText user = new EditText(activity);
        user.setHint("用户名（匿名留空）");
        EditText pass = new EditText(activity);
        pass.setHint("密码");
        for (EditText e : new EditText[]{proto, hostEdit, share, user, pass}) box.addView(e);
        new AlertDialog.Builder(activity).setTitle("添加局域网服务器")
            .setView(box)
            .setPositiveButton("保存并浏览", (d, w) -> {
                LanServerConfig server = new LanServerConfig();
                String p = proto.getText().toString().trim().toLowerCase(Locale.ROOT);
                server.protocol = p.isEmpty() ? LanServerConfig.PROTO_SMB : p;
                server.host = hostEdit.getText().toString().trim();
                server.shareOrPath = share.getText().toString().trim();
                server.username = user.getText().toString().trim();
                server.password = pass.getText().toString();
                server.anonymous = server.username.isEmpty();
                if (server.host.isEmpty()) return;
                LanServerConfig.Store.upsertServer(activity, server);
                browseLanServer(server, server.shareOrPath);
            }).setNegativeButton("取消", null).show();
    }

    private void scanDlna() {
        status("正在扫描局域网 DLNA / SMB 设备…");
        LanScanner.scanAsync(activity, discovered -> {
            if (discovered != null) {
                for (LanServerConfig server : discovered) {
                    LanServerConfig.Store.upsertServer(activity, server);
                }
            }
            main.post(() -> {
                status("扫描完成，发现 " + (discovered == null ? 0 : discovered.size()) + " 台设备");
                openLanDialog();
            });
        });
    }

    private void browseLanServer(LanServerConfig server, String pathOrId) {
        new Thread(() -> {
            try {
                List<LanServerConfig.MediaItem> items = LanMediaHub.list(server, server.shareOrPath, pathOrId);
                main.post(() -> showLanItems(server, items));
            } catch (Exception error) {
                main.post(() -> status("无法列出目录: " + error.getMessage()));
            }
        }, "Cv10LanBrowse").start();
    }

    private void showLanItems(LanServerConfig server, List<LanServerConfig.MediaItem> items) {
        List<String> labels = new ArrayList<>();
        for (LanServerConfig.MediaItem item : items) {
            labels.add((item.directory ? "📁 " : item.isVideo() ? "🎬 " : "  ") + item.name);
        }
        new AlertDialog.Builder(activity).setTitle(server.displayTitle())
            .setItems(labels.toArray(new String[0]), (d, which) -> {
                LanServerConfig.MediaItem item = items.get(which);
                if (item.directory) {
                    browseLanServer(server, item.path);
                } else if (item.isVideo()) {
                    Cv10PhoneCastMediaSettings.setSource(activity, Cv10PhoneCastMediaSettings.SOURCE_NETWORK);
                    host.onSourceChanged(Cv10PhoneCastMediaSettings.SOURCE_NETWORK);
                    ensureCasting();
                    Cv10PhoneCastMediaController c = host.controller();
                    if (c != null) c.playLanItem(server, item, Cv10PhoneCastMediaSettings.cinemaStereoMode(activity));
                    status("正在播放: " + item.name);
                } else {
                    status("不支持的文件类型: " + item.name);
                }
            }).setNegativeButton("返回", null).show();
    }

    private void openCloudDialog() {
        List<CloudAccountConfig> accounts = CloudAccountConfig.loadAll(activity);
        List<String> labels = new ArrayList<>();
        for (CloudAccountConfig a : accounts) labels.add(a.provider + " · " + a.displayName);
        labels.add("＋ 扫码登录云盘（WebDAV / 115 / 阿里云 / OneDrive）");
        new AlertDialog.Builder(activity).setTitle("云盘账号")
            .setItems(labels.toArray(new String[0]), (d, which) -> {
                if (which < accounts.size()) {
                    status("云盘已登录: " + accounts.get(which).displayName +
                           "（可在网络地址中填入直链播放）");
                } else {
                    openCloudQrLogin();
                }
            }).show();
    }

    private void openCloudQrLogin() {
        final String[] providers = {"webdav", "115", "aliyun", "onedrive"};
        new AlertDialog.Builder(activity).setTitle("选择云盘").setItems(providers, (d, which) -> {
            String provider = providers[which];
            if ("webdav".equals(provider)) {
                LinearLayout box = new LinearLayout(activity);
                box.setOrientation(LinearLayout.VERTICAL);
                EditText url = new EditText(activity);
                url.setHint("WebDAV 地址");
                EditText user = new EditText(activity);
                user.setHint("用户名");
                EditText pass = new EditText(activity);
                pass.setHint("密码");
                box.addView(url); box.addView(user); box.addView(pass);
                new AlertDialog.Builder(activity).setTitle("WebDAV 账号")
                    .setView(box).setPositiveButton("保存", (dd, w) -> {
                        CloudAccountConfig cfg = new CloudAccountConfig("webdav",
                            url.getText().toString().trim());
                        cfg.cookie = user.getText().toString().trim() + ":" + pass.getText().toString();
                        CloudAccountConfig.saveAll(activity, java.util.Collections.singletonList(cfg));
                        status("WebDAV 账号已保存");
                    }).show();
                return;
            }
            status("正在获取 " + provider + " 登录二维码…");
            new Thread(() -> {
                try {
                    dev.pulsar.home.CloudDriveClient.QrLoginSession session =
                        dev.pulsar.home.CloudDriveClient.startQrLogin(provider);
                    main.post(() -> showQrLogin(session));
                } catch (Exception error) {
                    main.post(() -> status("获取二维码失败: " + error.getMessage()));
                }
            }, "Cv10CloudQr").start();
        }).show();
    }

    private void showQrLogin(dev.pulsar.home.CloudDriveClient.QrLoginSession session) {
        if (session == null) {
            status("该云盘暂不支持扫码登录");
            return;
        }
        android.widget.ImageView image = new android.widget.ImageView(activity);
        try {
            image.setImageBitmap(QrCodeBitmap.renderBitmap(session.qrContent, 512));
        } catch (Exception ignored) {}
        TextView hint = new TextView(activity);
        hint.setText(session.hintText + (session.userCode == null ? "" : "\n验证码: " + session.userCode));
        hint.setTextSize(13f);
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.addView(image);
        box.addView(hint);
        new AlertDialog.Builder(activity).setTitle("扫码登录 " + session.provider)
            .setView(box)
            .setPositiveButton("已扫码，检查登录", (d, w) -> pollCloudQr(session))
            .setNegativeButton("取消", null).show();
    }

    private void pollCloudQr(dev.pulsar.home.CloudDriveClient.QrLoginSession session) {
        new Thread(() -> {
            try {
                dev.pulsar.home.CloudDriveClient.QrPollResult result =
                    dev.pulsar.home.CloudDriveClient.pollQrLogin(session);
                main.post(() -> {
                    if (result != null && result.state ==
                        dev.pulsar.home.CloudDriveClient.QrPollResult.STATE_CONFIRMED) {
                        CloudAccountConfig.saveAll(activity,
                            java.util.Collections.singletonList(result.account));
                        status("云盘登录成功: " + result.account.displayName);
                    } else {
                        status(result == null ? "登录失败" : result.message);
                    }
                });
            } catch (Exception error) {
                main.post(() -> status("检查失败: " + error.getMessage()));
            }
        }, "Cv10CloudPoll").start();
    }

    void status(String message) {
        if (statusText != null && message != null) statusText.setText(message);
    }

    private static int parseInt(String s, int fallback) {
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return fallback; }
    }

    private void header(LinearLayout root, String text) {
        TextView v = new TextView(activity);
        v.setText(text);
        v.setTextSize(14f);
        v.setPadding(0, 18, 0, 4);
        v.setTextColor(android.graphics.Color.rgb(160, 185, 210));
        root.addView(v);
    }

    /** Map PULSAR subpixel direction (0, +/-1 X, +/-2 Y, 3 CV10 split-eye) to the button row index. */
    private static int subpixelIndex(int direction) {
        switch (direction) {
            case 1:  return 1;
            case -1: return 2;
            case 2:  return 3;
            case -2: return 4;
            case Cv10PhoneCastMediaSettings.SUBPIXEL_CV10_EYES: return 5;
            default: return 0;
        }
    }

    private void row(LinearLayout root, String[] labels, Runnable[] actions, int selected) {
        LinearLayout r = new LinearLayout(activity);
        r.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < labels.length; i++) {
            final int idx = i;
            Button b = new Button(activity);
            b.setText(labels[i]);
            b.setTextSize(12f);
            b.setSelected(i == selected);
            b.setTextColor(i == selected ? android.graphics.Color.WHITE
                                         : android.graphics.Color.rgb(150, 170, 195));
            b.setOnClickListener(v -> {
                actions[idx].run();
                for (int j = 0; j < r.getChildCount(); j++) {
                    Button child = (Button) r.getChildAt(j);
                    child.setSelected(j == idx);
                    child.setTextColor(j == idx ? android.graphics.Color.WHITE
                                                : android.graphics.Color.rgb(150, 170, 195));
                }
            });
            r.addView(b, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        }
        root.addView(r);
    }

    private void smallButton(LinearLayout root, String label, Runnable action) {
        Button b = new Button(activity);
        b.setText(label);
        b.setTextSize(13f);
        b.setOnClickListener(v -> action.run());
        root.addView(b, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
    }
}
