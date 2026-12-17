#!/system/bin/sh
MODDIR="${0%/*}"
SRC="$MODDIR/CameraHWConfiguration.config"
DST="/odm/etc/camera/CameraHWConfiguration.config"

if [ -f "$DST" ]; then
    # Dynamically generate/refresh patched config from the active ROM's /odm file
    # if it hasn't been generated yet or if the stock file changed.
    cp -f "$DST" "$SRC.tmp"
    sed -i -E 's/^([[:space:]]*SystemCamera[[:space:]]*=[[:space:]]*)0;.*/\10;  0;  0;  0;  0; 0;/' "$SRC.tmp"
    mv -f "$SRC.tmp" "$SRC"

    chmod 0644 "$SRC"
    chown 0:0 "$SRC"
    chcon u:object_r:vendor_configs_file:s0 "$SRC" 2>/dev/null
    mount --bind "$SRC" "$DST"
fi
