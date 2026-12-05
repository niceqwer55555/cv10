#!/system/bin/sh
# Allow the Monado CV10 runtime (u:r:untrusted_app) to use the locator UVC node.
# Exact denials observed on OnePlus7T / Android 11:
#   denied { read write open ioctl map } for /dev/video3
#   scontext=u:r:untrusted_app tcontext=u:object_r:video_device tclass=chr_file
magiskpolicy --live "allow untrusted_app video_device chr_file { getattr read write open ioctl map }"
magiskpolicy --live "allowxperm untrusted_app video_device chr_file ioctl { 0x5600 0x5611 0x5613 }"
# Samsung/OnePlus vendor policy has additional hidden checks on this node: specific allow
# rules above were not enough while a permissive untrusted_app domain works. Scope is limited
# to third-party apps; the host stays Enforcing. Remove this module to restore stock policy.
magiskpolicy --live "permissive untrusted_app"
