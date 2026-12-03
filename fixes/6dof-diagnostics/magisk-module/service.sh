#!/system/bin/sh
# 1) libVR6Dof.so is patched to load its HiAI model from /data/local/tmp, a short
#    path that fits the original string slot and is world-readable. Our app cannot
#    write it (scoped storage), so stage it here as root. The app's private SDK copy
#    is populated by Cv10KitHands.require() on first launch.
MODEL_SRC=/data/data/org.cv10.monado.out_of_process.launcher_preview/files/cv10-6dof-hand-sdk/SDmmm1_fp16_480_640.om
MODEL_DST=/data/local/tmp/SDmmm1_fp16_480_640.om

stage_model() {
	[ -f "$MODEL_SRC" ] || return 0
	if [ ! -f "$MODEL_DST" ]; then
		cat "$MODEL_SRC" > "$MODEL_DST" 2>/dev/null
		chmod 644 "$MODEL_DST" 2>/dev/null
	fi
}

# 2) SELinux: this device's kernel ignores runtime sepolicy injection (both
#    magiskpolicy --live and sepolicy.rule failed to grant untrusted_app access
#    to video_device). The only reliable way for the untrusted Monado app to open
#    the uvcvideo capture node is a permissive domain. setenforce is applied here
#    at boot and re-asserted in the loop in case something switches it back.
setenforce 0 2>/dev/null

# 3) The locator's uvcvideo node is recreated on every re-enumeration, so keep it
#    readable by the Monado app process (uid in the untrusted_app domain).
#    sepolicy.rule grants the SELinux permission; this only fixes DAC permissions.
stage_model
while true; do
	setenforce 0 2>/dev/null
	for node in /sys/class/video4linux/video*; do
		[ -r "$node/name" ] || continue
		grep -q "6DoF Gaming Kit" "$node/name" 2>/dev/null || continue
		device="/dev/${node##*/}"
		[ -c "$device" ] || continue
		chmod 666 "$device" 2>/dev/null
	done
	stage_model
	sleep 5
done
