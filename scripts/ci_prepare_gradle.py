import os
import pathlib

gradle_path = pathlib.Path("app/build.gradle.kts")
content = gradle_path.read_text(encoding="utf-8")

content = content.replace("compileSdk = 37", "compileSdk = 36")
content = content.replace("targetSdk = 37", "targetSdk = 36")
content = content.replace('buildToolsVersion = "37.0.0"', 'buildToolsVersion = "36.0.0"')

ndk_home = os.environ.get("ANDROID_NDK_LATEST_HOME", "")
if ndk_home:
    ndk_ver = os.path.basename(ndk_home.rstrip("/"))
    content = content.replace('ndkVersion = "30.0.16248370"', f'ndkVersion = "{ndk_ver}"')

content = content.replace('    implementation("androidx.exifinterface:exifinterface:1.3.7")\n', "")

gradle_path.write_text(content, encoding="utf-8")
print("CI Gradle ayarlari guncellendi.")
