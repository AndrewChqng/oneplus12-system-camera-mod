#!/system/bin/sh
MODDIR="${0%/*}"
RESETPROP="/data/adb/ksu/bin/resetprop"
[ -x "$RESETPROP" ] || RESETPROP="$(command -v resetprop 2>/dev/null || true)"

while [ "$(getprop sys.boot_completed)" != "1" ]; do
    sleep 2
done

PKG_FILE="/data/adb/unlock-system-camera/packages.txt"
PKGS_SEMI=""
PKGS_COMMA=""

if [ -f "$PKG_FILE" ]; then
    while IFS= read -r line || [ -n "$line" ]; do
        pkg="$(printf '%s' "$line" | tr -d ' \t\r')"
        case "$pkg" in
            ""|\#*) continue ;;
        esac
        PKGS_SEMI="${PKGS_SEMI}${pkg};"
        if [ -n "$PKGS_COMMA" ]; then
            PKGS_COMMA="${PKGS_COMMA},${pkg}"
        else
            PKGS_COMMA="${pkg}"
        fi
    done < "$PKG_FILE"
fi

if [ -z "$PKGS_SEMI" ]; then
    PKGS_SEMI="net.sourceforge.opencamera;"
    PKGS_COMMA="net.sourceforge.opencamera"
fi

BASE_PRIV="com.mediatek.expert.mtkcamhelper;com.aiunit.aon;"
BASE_AUX="org.codeaurora.snapcam"

if [ -n "$RESETPROP" ]; then
    "$RESETPROP" ro.camera.privileged.3rdpartyApp "${BASE_PRIV}${PKGS_SEMI}"
    "$RESETPROP" vendor.camera.aux.packagelist "${BASE_AUX},${PKGS_COMMA}"
fi
setprop persist.vendor.camera.privapp.list "${BASE_AUX},${PKGS_COMMA}"
