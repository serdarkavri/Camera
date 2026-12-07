import pathlib
import re


def patch_manifest_large_heap() -> None:
    manifest_path = pathlib.Path("app/src/main/AndroidManifest.xml")
    if not manifest_path.exists():
        print("[UYARI] AndroidManifest.xml bulunamadi, atlandi.")
        return

    text = manifest_path.read_text(encoding="utf-8")
    if 'android:largeHeap="true"' in text:
        print("[BILGI] AndroidManifest.xml zaten android:largeHeap=\"true\" iceriyor.")
        return

    updated, count = re.subn(
        r'(<application\b)',
        r'\1\n        android:largeHeap="true"',
        text,
        count=1,
    )
    if count == 1:
        manifest_path.write_text(updated, encoding="utf-8")
        print("[OK] AndroidManifest.xml -> android:largeHeap=\"true\" eklendi.")
    else:
        print("[UYARI] <application> etiketi AndroidManifest.xml icinde bulunamadi.")


if __name__ == "__main__":
    patch_manifest_large_heap()
