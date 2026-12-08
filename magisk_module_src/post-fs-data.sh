#!/system/bin/sh
MODDIR=${0%/*}
export PATH="/data/adb/ksu/bin:/data/adb/ap/bin:/data/adb/magisk:$PATH"

# 1. Kurulu app.grapheneos.camera.dev APK'si guncellendiyse priv-app kopyasini bayt-bazli (cmp -s) yenile
FOUND_APK=$(find /data/app -maxdepth 4 -type f -name "base.apk" 2>/dev/null | grep "app.grapheneos.camera.dev" | head -n 1)
if [ -z "$FOUND_APK" ]; then
    FOUND_APK=$(find /data/app -maxdepth 4 -type f -name "base.apk" 2>/dev/null | grep "app.grapheneos.camera" | head -n 1)
fi

if [ -n "$FOUND_APK" ] && [ -f "$FOUND_APK" ]; then
    DST_DIR="$MODDIR/system/priv-app/GrapheneOSCameraDev"
    DST_APK="$DST_DIR/GrapheneOSCameraDev.apk"
    mkdir -p "$DST_DIR"
    NEED_SYNC=0
    if [ ! -f "$DST_APK" ]; then
        NEED_SYNC=1
    elif command -v cmp >/dev/null 2>&1; then
        cmp -s "$FOUND_APK" "$DST_APK" || NEED_SYNC=1
    else
        SRC_SZ=$(stat -c %s "$FOUND_APK" 2>/dev/null || wc -c < "$FOUND_APK")
        DST_SZ=$(stat -c %s "$DST_APK" 2>/dev/null || echo 0)
        [ "$SRC_SZ" != "$DST_SZ" ] && NEED_SYNC=1
    fi
    if [ "$NEED_SYNC" = "1" ]; then
        cp -f "$FOUND_APK" "$DST_APK"
        chmod 0644 "$DST_APK"
        chown 0:0 "$DST_APK" 2>/dev/null || true
    fi
fi

chcon -R u:object_r:system_file:s0 "$MODDIR/system/priv-app" 2>/dev/null || true
chcon -R u:object_r:system_file:s0 "$MODDIR/system/etc" 2>/dev/null || true

# 2. Yardimci (Aux) Fiziksel Lensleri & Max Resolution'i ac (mevcut Samsung listesini koruyarak)
PROP_TOOL="setprop"
if command -v resetprop >/dev/null 2>&1; then PROP_TOOL="resetprop"; fi

append_prop() {
    KEY="$1"
    VAL="$2"
    CUR=$(getprop "$KEY" 2>/dev/null)
    case ",$CUR," in
        *",$VAL,"*) ;;
        *)
            if [ -z "$CUR" ]; then
                $PROP_TOOL "$KEY" "$VAL" 2>/dev/null || true
            else
                $PROP_TOOL "$KEY" "$CUR,$VAL" 2>/dev/null || true
            fi
            ;;
    esac
}

for PKG in app.grapheneos.camera.dev app.grapheneos.camera app.grapheneos.camera.play app.grapheneos.camera.debug; do
    append_prop vendor.camera.aux.packagelist "$PKG"
    append_prop camera.aux.packagelist "$PKG"
    append_prop persist.vendor.camera.privapp.list "$PKG"
done
$PROP_TOOL persist.vendor.camera.exposeAuxCameras 1 2>/dev/null || true

# 3. Systemless CamX Override ($MODDIR/system/vendor/etc/camera uzerinden OverlayFS/MagicMount + vendor_configs_file SELinux)
TARGET_CAMX="/vendor/etc/camera/camxoverridesettings.txt"
OVL_CAMX_DIR="$MODDIR/system/vendor/etc/camera"
OVL_CAMX="$OVL_CAMX_DIR/camxoverridesettings.txt"

if [ -d "/vendor/etc/camera" ]; then
    mkdir -p "$OVL_CAMX_DIR"
    if [ -f "$TARGET_CAMX" ] && ! grep -q "S25U Rust ISP Bridge" "$TARGET_CAMX" 2>/dev/null; then
        cp -f "$TARGET_CAMX" "$OVL_CAMX"
    elif [ ! -f "$OVL_CAMX" ]; then
        : > "$OVL_CAMX"
    fi

    add_camx_opt() {
        K="$1"
        V="$2"
        if ! grep -q "^${K}=" "$OVL_CAMX" 2>/dev/null; then
            echo "${K}=${V}" >> "$OVL_CAMX"
        fi
    }

    if ! grep -q "S25U Rust ISP Bridge" "$OVL_CAMX" 2>/dev/null; then
        echo "" >> "$OVL_CAMX"
        echo "# --- S25U Rust ISP Bridge v29 ---" >> "$OVL_CAMX"
    fi
    add_camx_opt "exposeAuxCameras" "1"
    add_camx_opt "enableMCTF" "TRUE"
    add_camx_opt "enableMaxResolutionSensor" "TRUE"
    add_camx_opt "enableSWMFNR" "TRUE"
    chmod 0644 "$OVL_CAMX"
    chown 0:0 "$OVL_CAMX" 2>/dev/null || true
    chcon -R u:object_r:vendor_configs_file:s0 "$MODDIR/system/vendor/etc/camera" 2>/dev/null || \
        chcon -R u:object_r:system_file:s0 "$MODDIR/system/vendor" 2>/dev/null || true

    if [ -f "$TARGET_CAMX" ] && ! grep -q "S25U Rust ISP Bridge" "$TARGET_CAMX" 2>/dev/null; then
        mount -o bind "$OVL_CAMX" "$TARGET_CAMX" 2>/dev/null || true
    fi
fi
