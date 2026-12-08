# SPDX-License-Identifier: GPL-3.0-or-later
# Real-time CV10 hand pose tuner: sliders write debug.cv10.* system properties through adb.
# The runtime reloads the properties once per second, so changes appear in the 3D launcher
# without rebuilding or restarting. Position offsets are in metres in the published
# head/world frame; orientation offsets are model-local degrees.
import subprocess
import time
import tkinter as tk
import traceback
import faulthandler
from tkinter import ttk

CRASH_LOG = r"f:\PY\cv10\.research\tmp\tune_crash.log"
_fault = open(CRASH_LOG, "a", buffering=1)
faulthandler.enable(file=_fault)


def log_exception(exc, value, tb):
    traceback.print_exception(exc, value, tb, file=_fault)
    _fault.flush()

ADB_DEFAULT = r"F:\Tools\AndroidSDK\platform-tools\adb.exe"
SERIAL_DEFAULT = "192.168.43.50:5555"
PACKAGE = "org.cv10.monado.out_of_process.launcher_preview"

# name, label, min, max, resolution, initial
POSITION = [
    ("debug.cv10.pos_x_l", "L X", -0.50, 0.50, 0.005, 0.0),
    ("debug.cv10.pos_y_l", "L Y", -0.50, 0.50, 0.005, 0.0),
    ("debug.cv10.pos_z_l", "L Z", -0.80, 0.20, 0.005, 0.0),
    ("debug.cv10.pos_x_r", "R X", -0.50, 0.50, 0.005, 0.0),
    ("debug.cv10.pos_y_r", "R Y", -0.50, 0.50, 0.005, 0.0),
    ("debug.cv10.pos_z_r", "R Z", -0.80, 0.20, 0.005, 0.0),
]
ORIENTATION = [
    ("debug.cv10.hand_cal_pitch_l", "L pitch", -180, 180, 1, -90.0),
    ("debug.cv10.hand_cal_roll_l", "L roll", -180, 180, 1, 0.0),
    ("debug.cv10.hand_cal_yaw_l", "L yaw", -180, 180, 1, 0.0),
    ("debug.cv10.hand_cal_pitch_r", "R pitch", -180, 180, 1, 0.0),
    ("debug.cv10.hand_cal_roll_r", "R roll", -180, 180, 1, -90.0),
    ("debug.cv10.hand_cal_yaw_r", "R yaw", -180, 180, 1, 0.0),
]
ALL = POSITION + ORIENTATION


class Tuner:
    def __init__(self, root):
        self.root = root
        self.root.title("CV10 hand pose tuner")
        self.scales = {}
        self.labels = {}
        self.reading = False
        self.pending = {}
        self.flush_scheduled = False

        top = ttk.Frame(root, padding=8)
        top.pack(fill="x")
        ttk.Label(top, text="adb").pack(side="left")
        self.adb = ttk.Entry(top, width=42)
        self.adb.insert(0, ADB_DEFAULT)
        self.adb.pack(side="left", padx=4)
        ttk.Label(top, text="serial").pack(side="left")
        self.serial = ttk.Entry(top, width=20)
        self.serial.insert(0, SERIAL_DEFAULT)
        self.serial.pack(side="left", padx=4)
        self.lock_var = tk.BooleanVar(value=False)
        ttk.Checkbutton(top, text="锁定位置(忽略摄像头)", variable=self.lock_var,
                        command=self.apply_lock).pack(side="left", padx=(12, 0))

        body = ttk.Frame(root, padding=8)
        body.pack(fill="both", expand=True)
        self._section(body, "Position offsets (metres, published world frame)", POSITION, 0)
        self._section(body, "Model-local orientation offsets (degrees)", ORIENTATION, len(POSITION) + 1)

        buttons = ttk.Frame(root, padding=8)
        buttons.pack(fill="x")
        ttk.Button(buttons, text="读取当前", command=self.read_current).pack(side="left", padx=3)
        ttk.Button(buttons, text="位置归零", command=self.reset_position).pack(side="left", padx=3)
        ttk.Button(buttons, text="方向归零", command=self.reset_orientation).pack(side="left", padx=3)
        ttk.Button(buttons, text="回中", command=self.recenter).pack(side="left", padx=3)
        ttk.Button(buttons, text="输出参数", command=self.dump_values).pack(side="left", padx=3)
        ttk.Label(buttons, text="外参").pack(side="left", padx=(12, 2))
        self.extrinsic = ttk.Combobox(buttons, width=4, values=["0", "1", "2"], state="readonly")
        self.extrinsic.set("2")
        self.extrinsic.pack(side="left")
        self.extrinsic.bind("<<ComboboxSelected>>", lambda _e: self.apply_extrinsic())

        self.status = ttk.Label(root, text="拖动滑杆后松开即应用；运行时 1 秒内生效。", padding=(8, 4))
        self.status.pack(fill="x")
        self.output = tk.Text(root, height=7)
        self.output.pack(fill="both", expand=True, padx=8, pady=(0, 8))

    def _section(self, parent, title, items, row0):
        ttk.Label(parent, text=title, font=("Segoe UI", 9, "bold")).grid(
            row=row0, column=0, columnspan=3, sticky="w", pady=(6, 2))
        for i, (name, label, lo, hi, res, initial) in enumerate(items):
            ttk.Label(parent, text=label, width=7).grid(row=row0 + 1 + i, column=0, sticky="w")
            scale = ttk.Scale(parent, from_=lo, to=hi, orient="horizontal", length=360)
            scale.set(initial)
            scale.grid(row=row0 + 1 + i, column=1, sticky="we", padx=4)
            value = ttk.Label(parent, width=8)
            value.grid(row=row0 + 1 + i, column=2, sticky="e")
            self.scales[name] = scale
            self.labels[name] = value
            scale.configure(command=lambda _v, n=name: self._on_move(n))
            scale.bind("<ButtonRelease-1>", lambda _e, n=name: self.queue_prop(n))
        parent.columnconfigure(1, weight=1)

    def _on_move(self, name):
        if self.reading:
            return
        self.labels[name].configure(text=self.fmt(name))

    def fmt(self, name):
        value = self.scales[name].get()
        return f"{value:.3f}" if name.startswith("debug.cv10.pos") else f"{value:.0f}"

    def adb_cmd(self, *args):
        return [self.adb.get(), "-s", self.serial.get(), "shell", *args]

    def queue_prop(self, name):
        self.labels[name].configure(text=self.fmt(name))
        value = self.fmt(name)
        self.pending[name] = self.adb_cmd("setprop", name, value)
        self._schedule_flush()
        self.status.configure(text=f"apply {name}={value}")

    def apply_extrinsic(self):
        value = self.extrinsic.get()
        self.pending["debug.cv10.imu_extrinsic"] = self.adb_cmd(
            "setprop", "debug.cv10.imu_extrinsic", value)
        self._schedule_flush()
        self.status.configure(text=f"apply debug.cv10.imu_extrinsic={value}")

    def apply_lock(self):
        value = "1" if self.lock_var.get() else "0"
        self.pending["debug.cv10.lock_position"] = self.adb_cmd(
            "setprop", "debug.cv10.lock_position", value)
        self._schedule_flush()
        self.status.configure(text=f"apply debug.cv10.lock_position={value}")

    def _schedule_flush(self):
        if not self.flush_scheduled:
            self.flush_scheduled = True
            self.root.after(150, self._flush)

    def _flush(self):
        # Non-blocking: never wait for adb on the Tk thread, and never touch Tk from a
        # background thread (that aborts the process with Tcl_AsyncDelete).
        for args in self.pending.values():
            try:
                subprocess.Popen(args, stdout=subprocess.DEVNULL,
                                 stderr=subprocess.DEVNULL)
            except Exception as error:
                print("adb failed:", error)
        self.pending.clear()
        self.flush_scheduled = False

    def read_current(self):
        names = [item[0] for item in ALL]
        # One adb call: a chain of getprop commands read back by the remote shell.
        script = "; ".join(f"getprop {name}" for name in names)
        try:
            out = subprocess.run(self.adb_cmd(script), capture_output=True,
                                 text=True, timeout=8).stdout.splitlines()
        except Exception as error:
            self.status.configure(text=f"读取失败: {error}")
            return
        self.reading = True
        try:
            for name, value in zip(names, out):
                value = value.strip()
                if not value:
                    continue
                try:
                    self.scales[name].set(float(value))
                except ValueError:
                    continue
                self.labels[name].configure(text=self.fmt(name))
            try:
                ext = subprocess.run(
                    self.adb_cmd("getprop", "debug.cv10.imu_extrinsic"),
                    capture_output=True, text=True, timeout=5).stdout.strip()
                if ext in ("0", "1", "2"):
                    self.extrinsic.set(ext)
                lock = subprocess.run(
                    self.adb_cmd("getprop", "debug.cv10.lock_position"),
                    capture_output=True, text=True, timeout=5).stdout.strip()
                self.lock_var.set(lock == "1")
            except Exception:
                pass
        finally:
            self.reading = False
        self.status.configure(text="已读取当前参数")

    def _set_all(self, items, value):
        for name, _label, _lo, _hi, _res, _initial in items:
            self.scales[name].set(value)
            self.labels[name].configure(text=self.fmt(name))
            self.queue_prop(name)

    def reset_position(self):
        self._set_all(POSITION, 0.0)

    def reset_orientation(self):
        self._set_all(ORIENTATION, 0.0)

    def recenter(self):
        # A fresh epoch makes the runtime re-align both hand yaws to the head forward.
        value = str(int(time.time() * 1000))
        self.pending["debug.cv10.recenter"] = self.adb_cmd(
            "setprop", "debug.cv10.recenter", value)
        self._schedule_flush()
        self.status.configure(text="已发送回中")

    def dump_values(self):
        lines = ["adb shell " + " ".join(
            ["setprop", name, self.fmt(name)]) for name, *_ in ALL]
        lines.append(f"adb shell setprop debug.cv10.imu_extrinsic {self.extrinsic.get()}")
        text = "\n".join(lines)
        self.output.delete("1.0", "end")
        self.output.insert("end", text)
        try:
            self.root.clipboard_clear()
            self.root.clipboard_append(text)
        except tk.TclError:
            pass
        self.status.configure(text="参数已输出并复制到剪贴板")


if __name__ == "__main__":
    root = tk.Tk()
    root.report_callback_exception = log_exception
    root.geometry("640x720")
    Tuner(root)
    try:
        root.mainloop()
    except BaseException:
        with open(CRASH_LOG, "a") as log:
            traceback.print_exc(file=log)
        raise
