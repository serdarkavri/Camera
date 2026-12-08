#!/system/bin/sh
export PATH="/data/adb/ksu/bin:/data/adb/ap/bin:/data/adb/magisk:$PATH"
while [ "$(getprop sys.boot_completed)" != "1" ]; do
    sleep 2
done
sleep 3

PROP_TOOL="setprop"
if command -v resetprop >/dev/null 2>&1; then PROP_TOOL="resetprop"; fi

INSTALLED_PKGS=$(pm list packages 2>/dev/null | grep "app.grapheneos.camera" | sed 's/package://g' | tr -d '\r')
for PKG in $INSTALLED_PKGS; do
    for KEY in vendor.camera.aux.packagelist camera.aux.packagelist persist.vendor.camera.privapp.list; do
        CUR=$(getprop "$KEY" 2>/dev/null)
        case ",$CUR," in
            *",$PKG,"*) ;;
            *)
                if [ -z "$CUR" ]; then
                    $PROP_TOOL "$KEY" "$PKG" 2>/dev/null || true
                else
                    $PROP_TOOL "$KEY" "$CUR,$PKG" 2>/dev/null || true
                fi
                ;;
        esac
    done
    pm grant "$PKG" android.permission.SYSTEM_CAMERA 2>/dev/null || true
    pm grant "$PKG" android.permission.CAMERA_OPEN_CLOSE_LISTENER 2>/dev/null || true
done
$PROP_TOOL persist.vendor.camera.exposeAuxCameras 1 2>/dev/null || true
