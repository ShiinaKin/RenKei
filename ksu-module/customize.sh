#!/system/bin/sh
ui_print "- Installing RenKei Privileged Call Audio module"

if [ ! -f "$MODPATH/system/priv-app/RenKei/RenKei.apk" ]; then
  abort "! Missing system/priv-app/RenKei/RenKei.apk. Build the module with build-ksu-module.sh first."
fi

set_perm_recursive "$MODPATH" 0 0 0755 0644
ui_print "- Permissions configured for io.sakurasou.renkei"
ui_print "- Note: On newer KernelSU versions, ensure an overlayfs metamodule is installed so /system/priv-app mounts cleanly."
