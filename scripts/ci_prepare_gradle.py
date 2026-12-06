import pathlib
import re

gradle_path = pathlib.Path("app/build.gradle.kts")
content = gradle_path.read_text(encoding="utf-8")

# CI runner üzerinde SDK 37 henüz yoksa SDK 36'ya düşür
content = content.replace("compileSdk = 37", "compileSdk = 36")
content = content.replace("targetSdk = 37", "targetSdk = 36")
content = content.replace('buildToolsVersion = "37.0.0"', 'buildToolsVersion = "36.0.0"')
content = content.replace('ndkVersion = "30.0.16248370"', 'ndkVersion = "27.2.12479018"')

# GrapheneOS deposunda gömülü androidxc.exifinterface bulunduğu için harici androidx.exifinterface çakışmasını kaldır
content = content.replace('    implementation("androidx.exifinterface:exifinterface:1.3.7")\n', "")

gradle_path.write_text(content, encoding="utf-8")
print("CI Gradle ayarlari guncellendi.")
