#!/system/bin/sh
SKIPUNZIP=0

CFG="/odm/etc/camera/CameraHWConfiguration.config"
if [ ! -f "$CFG" ]; then
    abort "! $CFG not found. This module is for OnePlus 12 (waffle/lanai)."
fi

ui_print "- Unlock System Cameras (ID 4 & 5)"
ui_print "- Found $CFG"
set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm "$MODPATH/post-fs-data.sh" 0 0 0755
set_perm "$MODPATH/service.sh" 0 0 0755
set_perm "$MODPATH/uninstall.sh" 0 0 0755
