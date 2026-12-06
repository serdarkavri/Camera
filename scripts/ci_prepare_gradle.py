import os
import pathlib

gradle_path = pathlib.Path("app/build.gradle.kts")
content = gradle_path.read_text(encoding="utf-8")

sdk_root = pathlib.Path(os.environ.get("ANDROID_HOME", "/usr/local/lib/android/sdk"))
bt_dirs = sorted([d.name for d in (sdk_root / "build-tools").glob("37*")])
if bt_dirs:
    content = content.replace('buildToolsVersion = "37.0.0"', f'buildToolsVersion = "{bt_dirs[-1]}"')

ndk_home = os.environ.get("ANDROID_NDK_ROOT", "")
if ndk_home:
    ndk_ver = os.path.basename(ndk_home.rstrip("/"))
    content = content.replace('ndkVersion = "30.0.16248370"', f'ndkVersion = "{ndk_ver}"')

content = content.replace('    implementation("androidx.exifinterface:exifinterface:1.3.7")\n', "")

gradle_path.write_text(content, encoding="utf-8")
print(f"CI Gradle ayarlari guncellendi. BuildTools: {bt_dirs[-1] if bt_dirs else 'default'}")
