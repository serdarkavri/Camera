import pathlib
import re


def patch_manifest() -> None:
    manifest_path = pathlib.Path("app/src/main/AndroidManifest.xml")
    content = manifest_path.read_text(encoding="utf-8")

    entries = [
        (
            "HardwareAutoCameraActivity",
            (
                '\n        <activity\n'
                '            android:name="app.grapheneos.camera.isp.HardwareAutoCameraActivity"\n'
                '            android:exported="false"\n'
                '            android:screenOrientation="portrait"\n'
                '            android:theme="@style/Theme.AppCompat.NoActionBar" />\n'
            ),
        ),
        (
            "NaturalRawCameraActivity",
            (
                '\n        <activity\n'
                '            android:name="app.grapheneos.camera.isp.NaturalRawCameraActivity"\n'
                '            android:exported="false"\n'
                '            android:screenOrientation="portrait"\n'
                '            android:theme="@style/Theme.AppCompat.NoActionBar" />\n'
            ),
        ),
        (
            "NaturalRawUiInjectorProvider",
            (
                '\n        <provider\n'
                '            android:name="app.grapheneos.camera.isp.NaturalRawUiInjectorProvider"\n'
                '            android:authorities="${applicationId}.naturalraw.injector"\n'
                '            android:exported="false" />\n'
            ),
        ),
    ]

    modified = False
    for key, snippet in entries:
        if key not in content:
            idx = content.rfind("</application>")
            if idx == -1:
                raise RuntimeError("</application> etiketi AndroidManifest.xml icinde bulunamadi!")
            content = content[:idx] + snippet + "\n    " + content[idx:]
            modified = True
            print(f"[OK] AndroidManifest.xml dosyasina {key} eklendi.")

    if modified:
        manifest_path.write_text(content, encoding="utf-8")
    else:
        print("[BILGI] AndroidManifest.xml zaten tum M3E kayitlarini iceriyor.")


def detect_camerax_version() -> str:
    toml_path = pathlib.Path("gradle/libs.versions.toml")
    if toml_path.exists():
        toml = toml_path.read_text(encoding="utf-8")
        m = re.search(r'(?m)^camera[xX]?\s*=\s*"([^"]+)"', toml)
        if m:
            return m.group(1)

    for gpath in [pathlib.Path("app/build.gradle.kts"), pathlib.Path("app/build.gradle")]:
        if not gpath.exists():
            continue
        text = gpath.read_text(encoding="utf-8")
        m = re.search(r'androidx\.camera:camera-(?:core|camera2|lifecycle|view|video):([0-9]+\.[0-9]+\.[0-9]+[^"\']*)', text)
        if m:
            return m.group(1)
        m2 = re.search(r'(?:val|def)\s+camera[xX]?_?[vV]ersion\s*=\s*["\']([^"\']+)["\']', text)
        if m2:
            return m2.group(1)

    return "1.4.1"


def patch_gradle() -> None:
    gradle_path = pathlib.Path("app/build.gradle.kts")
    is_kts = True
    if not gradle_path.exists():
        gradle_path = pathlib.Path("app/build.gradle")
        is_kts = False

    if not gradle_path.exists():
        raise RuntimeError("app/build.gradle.kts veya app/build.gradle bulunamadi!")

    text = gradle_path.read_text(encoding="utf-8")
    if "camera-extensions" in text or "camera.extensions" in text:
        print(f"[BILGI] {gradle_path} zaten camera-extensions bagimliligini iceriyor.")
        return

    dep_line_re = re.compile(
        r'^([ \t]*implementation[\s(]+["\']androidx\.camera:camera-(?:core|camera2|video|view):)([^"\']+)(["\']\)?)',
        re.MULTILINE,
    )
    m = dep_line_re.search(text)
    if m:
        indent_prefix = m.group(1).split("androidx.camera:")[0]
        version_expr = m.group(2)
        suffix = m.group(3)
        ext_line = f"{indent_prefix}androidx.camera:camera-extensions:{version_expr}{suffix}"
        insert_pos = m.end()
        text = text[:insert_pos] + "\n" + ext_line + text[insert_pos:]
        gradle_path.write_text(text, encoding="utf-8")
        print(f"[OK] {gradle_path} dosyasina eklendi: {ext_line.strip()}")
        return

    ver = detect_camerax_version()
    ext_line = (
        f'    implementation("androidx.camera:camera-extensions:{ver}")'
        if is_kts
        else f"    implementation 'androidx.camera:camera-extensions:{ver}'"
    )
    dep_block = re.search(r'dependencies\s*\{', text)
    if not dep_block:
        raise RuntimeError(f"{gradle_path} icinde dependencies blogu bulunamadi!")

    insert_pos = dep_block.end()
    text = text[:insert_pos] + "\n" + ext_line + text[insert_pos:]
    gradle_path.write_text(text, encoding="utf-8")
    print(f"[OK] {gradle_path} dosyasina camera-extensions ({ver}) eklendi.")


if __name__ == "__main__":
    patch_manifest()
    patch_gradle()
