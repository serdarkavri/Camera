import pathlib
import re


def patch_maven_mirror() -> None:
    """
    GitHub Actions uzerinde Maven Central HTTP 429 sinirini asmak icin
    Google'in resmi Maven Central yansisini mavenCentral() oncesine ekler.
    """
    for fname in ["settings.gradle.kts", "settings.gradle"]:
        p = pathlib.Path(fname)
        if not p.exists():
            continue
        code = p.read_text(encoding="utf-8")
        mirror = "maven-central.storage-download.googleapis.com/maven2"
        if mirror in code:
            print(f"[BILGI] {fname} zaten Google Maven Central yansisini iceriyor.")
            return
        if fname.endswith(".kts"):
            snippet = 'maven(url = "https://maven-central.storage-download.googleapis.com/maven2")\n        mavenCentral()'
        else:
            snippet = 'maven { url "https://maven-central.storage-download.googleapis.com/maven2" }\n        mavenCentral()'
        new_code, n = re.subn(r'mavenCentral\(\)', snippet, code)
        if n > 0:
            p.write_text(new_code, encoding="utf-8")
            print(f"[OK] {fname} dosyasina Google Maven Central yansisi eklendi ({n} yer).")
        return


if __name__ == "__main__":
    patch_maven_mirror()
