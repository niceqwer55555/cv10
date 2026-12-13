// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.text.InputType;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import org.freedesktop.monado.openxr_runtime.StereoHands.Vec;

/** Kit geometry is independent of the Android host. Never persist a room origin. */
final class PlaneSetup {
    private static final PlaneCalibration.Geometry KIT = PlaneCalibration.CV10;
    private static final String PLACEMENT = "眼镜与两只手柄放在同一水平硬面上。眼镜朝前，左 X/Y、右 A/B。手柄靠灯环自然放稳，按键斜朝上。";
    private static volatile SharedPreferences prefs;
    private static volatile Session active;
    private record Motion(long ns, Vec accel, double omega) {}
    private record Offsets(float left, float right) {}
    private static final Offsets ZERO = new Offsets(0,0);

    private static final class Session {
        final ParallaxRuntimePose runtime;
        final OpticalHands hands;
        final String key;
        volatile Motion imu;
        volatile boolean measuring;
        volatile Offsets saved;

        Session(ParallaxRuntimePose runtime, OpticalHands hands, String key) {
            this.runtime=runtime;
            this.hands=hands;
            this.key=key;
            saved = new Offsets(prefs.getFloat(key+"L",0),prefs.getFloat(key+"R",0));
        }
    }

    static void init(Context context) {
        prefs = context.getSharedPreferences("cv10_plane", Context.MODE_PRIVATE);
    }

    static void connect(ParallaxRuntimePose runtime, OpticalHands hands, byte[] calibration, byte[] model) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            sha.update(calibration);
            byte[] hash = sha.digest(model);
            StringBuilder key = new StringBuilder("cv10_v1_");
            for (int i=0; i<12; i++) key.append(String.format(Locale.ROOT,"%02x",hash[i]&255));
            active = new Session(runtime,hands,key.toString());
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    static void disconnect(ParallaxRuntimePose runtime) {
        Session s=active;
        if (s != null && s.runtime==runtime) active=null;
    }

    static void motion(Cv10KitReport.Head head, long arrival) {
        Session s=active;
        if (s == null || !s.measuring) return;
        Motion prev=s.imu;
        if (prev!=null && arrival-prev.ns < 5_000_000L) return;
        // Same change of basis as OpticalHands. Use the locator IMU, not the tablet.
        s.imu=new Motion(arrival, new Vec(head.ay,-head.ax,head.az),
                Math.sqrt(head.gx*head.gx+head.gy*head.gy+head.gz*head.gz));
    }

    static float correction(boolean right, float trim) {
        Session s=active;
        Offsets p=s==null ? ZERO : s.saved;
        float value = trim + (right ? p.right : p.left);
        return Math.max(-.20f,Math.min(.20f,value));
    }

    static void addButton(LinearLayout content) {
        Button open=new Button(content.getContext());
        open.setText("平面校准 · 华为 6DoF");
        open.setOnClickListener(v -> new Panel(open.getContext()).show());
        content.addView(open);
    }

    private static String labels(double left, double right) {
        return String.format(Locale.ROOT,"左 %+.1f cm　右 %+.1f cm",left*100,right*100);
    }

    private static final class Panel implements Runnable {
        final Session session=active;
        final Context context;
        final LinearLayout body;
        final TextView message;
        final EditText height;
        final Button start, apply, clear;
        long began;
        double plane;
        PlaneCalibration collector;
        PlaneCalibration.Result result;
        PlaneCalibration.Floor reference;

        Panel(Context context) {
            this.context=context;
            body=new LinearLayout(context);
            body.setOrientation(LinearLayout.VERTICAL);
            int pad=Math.round(20*context.getResources().getDisplayMetrics().density);
            body.setPadding(pad,pad/2,pad,pad/2);
            text(PLACEMENT+"\n相距约 15～25 厘米，放在镜头前 30～50 厘米。点开始后静置 5 秒。");
            text("地面到平面的高度（厘米），放在地面填 0");
            height=new EditText(context);
            height.setInputType(InputType.TYPE_CLASS_NUMBER|InputType.TYPE_NUMBER_FLAG_DECIMAL);
            height.setSingleLine();
            height.setHint("0～250");
            height.setText(prefs.getString("plane_cm",""));
            body.addView(height);
            message=text("");
            start=button("开始采样",this::begin);
            apply=button("应用本次结果",this::save);
            clear=button("清除平面校准",this::reset);
            apply.setEnabled(false);
            if (session==null) {
                message.setText("请先启用双手柄光学定位，待套件连接后再打开本页。");
                start.setEnabled(false);
                clear.setEnabled(false);
            } else showSaved();
        }

        void showSaved() {
            Offsets p=session.saved;
            message.setText("当前光学校准　"+labels(p.left,p.right)+"\n"+
                    (session.runtime.floorActive() ? "地面参考在本次定位有效" : "地面未校准")+
                    "。上方手动微调另行叠加。");
            clear.setEnabled(!p.equals(ZERO)||session.runtime.floorActive());
        }

        TextView text(String value) {
            TextView line=new TextView(context);
            line.setTextSize(16);
            line.setText(value);
            body.addView(line);
            return line;
        }

        Button button(String label, Runnable action) {
            Button button=new Button(context);
            button.setText(label);
            button.setOnClickListener(v->action.run());
            body.addView(button);
            return button;
        }

        void show() {
            ScrollView scroll=new ScrollView(context);
            scroll.addView(body);
            AlertDialog dialog=new AlertDialog.Builder(context).setTitle("华为 6DoF 平面校准")
                    .setView(scroll).setNegativeButton("关闭",null).create();
            dialog.setOnDismissListener(d->stop());
            dialog.show();
        }

        boolean connected() {
            if (session!=null && session==active) return true;
            stop();
            message.setText("定位会话已变化，请重新打开校准。");
            start.setEnabled(false);
            apply.setEnabled(false);
            clear.setEnabled(false);
            return false;
        }

        void begin() {
            if (!connected()) return;
            apply.setEnabled(false);
            result=null;
            reference=null;
            try {
                plane=Double.parseDouble(height.getText().toString().trim().replace(',','.'))/100;
                if (!(plane>=0 && plane<=2.5)) throw new NumberFormatException();
            } catch (NumberFormatException invalid) {
                height.setError("请输入 0～250 厘米");
                return;
            }
            height.setEnabled(false);
            start.setEnabled(false);
            clear.setEnabled(false);
            session.imu=null;
            session.measuring=true;
            began=System.nanoTime();
            collector=new PlaneCalibration(began);
            run();
        }

        void stop() {
            body.removeCallbacks(this);
            if (session!=null) session.measuring=false;
        }

        public void run() {
            if (!connected()) return;
            long now=System.nanoTime();
            if (now-began < PlaneCalibration.DURATION) {
                var pair=session.hands.observation(now);
                Motion m=session.imu;
                if (pair!=null && m!=null && now-m.ns<=50_000_000L)
                    collector.add(pair.ns(),pair.left(),pair.right(),m.accel,m.omega);
                message.setText("请保持静止，还需 "+(5-(now-began)/1_000_000_000L)+" 秒　有效 "+collector.count()+" 帧"+
                        (pair==null ? "\n等待两只灯环同时可见" : ""));
                body.postDelayed(this,40);
                return;
            }
            stop();
            start.setEnabled(true);
            start.setText("重新采样");
            clear.setEnabled(true);
            try {
                result=collector.finish(plane,KIT);
                reference=session.runtime.floorAt(result,now);
                message.setText("建议修正　"+labels(result.left(),result.right())+"\n"+
                        (reference==null ? "头显背景未就绪，只应用手柄高度。" :
                        "应用后地面只在本次定位有效。")+"手动微调保持不变。");
                apply.setEnabled(true);
            } catch (IllegalArgumentException error) {
                message.setText(error.getMessage()+"。原设置未更改。");
                height.setEnabled(true);
            }
        }

        void save() {
            if (!connected() || result==null) return;
            var p=new Offsets((float)result.left(),(float)result.right());
            prefs.edit().putString("plane_cm",height.getText().toString().trim())
                    .putFloat(session.key+"L",p.left).putFloat(session.key+"R",p.right).apply();
            session.saved=p;
            if (reference!=null) session.runtime.applyFloor(reference);
            apply.setEnabled(false);
            height.setEnabled(true);
            showSaved();
        }

        void reset() {
            if (!connected()) return;
            session.saved=ZERO;
            session.runtime.clearFloor();
            prefs.edit().remove(session.key+"L").remove(session.key+"R").apply();
            result=null;
            reference=null;
            height.setEnabled(true);
            apply.setEnabled(false);
            showSaved();
        }
    }
}
