#!/system/bin/sh
# The locator's uvcvideo node is recreated on every re-enumeration, so keep it
# readable by the Monado app process (uid in the untrusted_app domain).
# sepolicy.rule grants the SELinux permission; this only fixes DAC permissions.
while true; do
	for node in /sys/class/video4linux/video*; do
		[ -r "$node/name" ] || continue
		grep -q "6DoF Gaming Kit" "$node/name" 2>/dev/null || continue
		device="/dev/${node##*/}"
		[ -c "$device" ] || continue
		chmod 666 "$device" 2>/dev/null
	done
	sleep 5
done
