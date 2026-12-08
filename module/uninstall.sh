#!/system/bin/sh
MODDIR="${0%/*}"
umount /odm/etc/camera/CameraHWConfiguration.config 2>/dev/null || true
rm -f "$MODDIR/CameraHWConfiguration.config" "$MODDIR/CameraHWConfiguration.config.tmp"
