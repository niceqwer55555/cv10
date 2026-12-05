#!/system/bin/sh
# The UVC node appears only while the 6DoF kit is connected and may be recreated
# with 0660 after every replug. Keep the matching node world-accessible so the
# runtime can open it even though Android did not put the app in the camera GID.
nohup /system/bin/sh -c '
  while true; do
    for node in /dev/video[0-9]*; do
      [ -e "$node" ] || continue
      name=${node#/dev/}
      desc=$(cat "/sys/class/video4linux/$name/name" 2>/dev/null)
      case "$desc" in
        *"6DoF Gaming Kit"*) chmod 0666 "$node" 2>/dev/null ;;
      esac
    done
    sleep 3
  done
' >/dev/null 2>&1 &
