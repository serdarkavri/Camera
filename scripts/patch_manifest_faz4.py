import pathlib

manifest_path = pathlib.Path("app/src/main/AndroidManifest.xml")
content = manifest_path.read_text(encoding="utf-8")

snippet = '''
        <activity
            android:name="app.grapheneos.camera.isp.NaturalRawCameraActivity"
            android:exported="false"
            android:screenOrientation="portrait"
            android:theme="@style/Theme.AppCompat.NoActionBar" />

        <provider
            android:name="app.grapheneos.camera.isp.NaturalRawUiInjectorProvider"
            android:authorities="${applicationId}.naturalraw.injector"
            android:exported="false" />
'''

if "NaturalRawCameraActivity" not in content:
    idx = content.rfind("</application>")
    if idx == -1:
        raise RuntimeError("</application> etiketi AndroidManifest.xml icinde bulunamadi!")
    content = content[:idx] + snippet + "\n    " + content[idx:]
    manifest_path.write_text(content, encoding="utf-8")
    print("[OK] AndroidManifest.xml Faz 4 Activity ve UI Injector ile guncellendi.")
else:
    print("[BILGI] AndroidManifest.xml zaten Faz 4 kayitlarini iceriyor.")
