#!/system/bin/sh
ui_print "===================================================="
ui_print " S25 Ultra Rust ISP ProVisual & CamX Bridge v29.0"
ui_print " app.grapheneos.camera.dev SYSTEM_CAMERA + MCTF 3DNR"
ui_print "===================================================="

# Kurulu app.grapheneos.camera.dev APK'sini /system/priv-app altina systemless bagla
FOUND_APK=""
for P in app.grapheneos.camera.dev app.grapheneos.camera app.grapheneos.camera.play app.grapheneos.camera.debug; do
    RAW_PATH=$(pm path "$P" 2>/dev/null | head -n 1 | sed 's/package://g' | tr -d '')
    if [ -n "$RAW_PATH" ] && [ -f "$RAW_PATH" ]; then
        FOUND_APK="$RAW_PATH"
        ui_print "- Paket bulundu: $P"
        break
    fi
done

if [ -z "$FOUND_APK" ]; then
    FOUND_APK=$(find /data/app -maxdepth 4 -type f -name "base.apk" 2>/dev/null | grep "app.grapheneos.camera" | head -n 1)
fi

if [ -n "$FOUND_APK" ] && [ -f "$FOUND_APK" ]; then
    mkdir -p "$MODPATH/system/priv-app/GrapheneOSCameraDev"
    cp -f "$FOUND_APK" "$MODPATH/system/priv-app/GrapheneOSCameraDev/GrapheneOSCameraDev.apk"
    ui_print "- SYSTEM_CAMERA icin priv-app APK kopyalandi."
else
    ui_print "- Not: APK daha sonra kurulursa uygulama acilisinda otomatik senkronize edilecek."
fi

set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm "$MODPATH/post-fs-data.sh" 0 0 0755
set_perm "$MODPATH/service.sh" 0 0 0755
chcon -R u:object_r:system_file:s0 "$MODPATH/system" 2>/dev/null || true
ui_print "- Kurulum tamamlandi! Etkinlesmesi icin cihazi yeniden baslatin."
