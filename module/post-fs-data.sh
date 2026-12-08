#!/system/bin/sh
MODDIR="${0%/*}"
SRC="$MODDIR/CameraHWConfiguration.config"
DST="/odm/etc/camera/CameraHWConfiguration.config"

if [ -f "$DST" ]; then
    # Dynamically generate/refresh patched config from the active ROM's /odm file
    # if it hasn't been generated yet or if the stock file changed.
    cp -f "$DST" "$SRC.tmp"
    sed -i -E 's/^([[:space:]]*SystemCamera[[:space:]]*=[[:space:]]*)0;.*/\10;  0;  0;  0;  0; 0;/' "$SRC.tmp"
    sed -i -E 's/^([[:space:]]*EngineerMode[[:space:]]*=[[:space:]]*com\.oplus\.engineercamera)[[:space:]]*$/\1;net.sourceforge.opencamera/' "$SRC.tmp"

    # Insert [OtherCamSensorSettingMap] entries for third-party full-res (QCFA) in opMode 0x0
    awk '
    /^\[OtherCamSensorSettingMap\]/ {
        print
        print "    net.sourceforge.opencamera[0]                                               =      -1;         -1;  8192;    6144;            0x0;           0"
        print "    net.sourceforge.opencamera[1]                                               =      -1;         -1;  8000;    6000;            0x0;           0"
        print "    net.sourceforge.opencamera[2]                                               =      -1;         -1;  9248;    6944;            0x0;           0"
        print "    net.sourceforge.opencamera[3]                                               =      -1;         -1;  6560;    4928;            0x0;           0"
        next
    }
    { print }
    ' "$SRC.tmp" > "$SRC.tmp2" && mv -f "$SRC.tmp2" "$SRC.tmp"

    mv -f "$SRC.tmp" "$SRC"

    chmod 0644 "$SRC"
    chown 0:0 "$SRC"
    chcon u:object_r:vendor_configs_file:s0 "$SRC" 2>/dev/null
    mount --bind "$SRC" "$DST"
fi
