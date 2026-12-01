#!/system/bin/sh
# 1) libVR6Dof.so hard-codes its HiAI model at the OEM package's external dir.
#    Android 11 scoped storage forbids our app from writing there, so stage it as root.
MODEL_SRC=/data/data/org.cv10.monado.out_of_process.launcher_preview/files/cv10-6dof-hand-sdk/SDmmm1_fp16_480_640.om
MODEL_DIR=/sdcard/Android/data/com.huawei.hvrsdkserverapp
MODEL_DST=$MODEL_DIR/SDmmm1_fp16_480_640.om

stage_model() {
	[ -f "$MODEL_SRC" ] || return 0
	mkdir -p "$MODEL_DIR" 2>/dev/null || return 0
	# Android 11 scoped storage blocks cross-package reads of external dirs even for
	# root-created files. Bind-mount our own SDK folder at the OEM path instead so the
	# library (running in our app's domain) can open the model.
	if ! mountpoint -q "$MODEL_DIR" 2>/dev/null; then
		mount -o bind "$(dirname "$MODEL_SRC")" "$MODEL_DIR" 2>/dev/null
	fi
	[ -f "$MODEL_DST" ] || return 0
}

# 2) The locator's uvcvideo node is recreated on every re-enumeration, so keep it
#    readable by the Monado app process (uid in the untrusted_app domain).
#    sepolicy.rule grants the SELinux permission; this only fixes DAC permissions.
stage_model
while true; do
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
