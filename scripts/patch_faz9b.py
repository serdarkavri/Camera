import pathlib
import re


def patch_manifest_360() -> None:
    manifest_path = pathlib.Path("app/src/main/AndroidManifest.xml")
    if not manifest_path.exists():
        raise RuntimeError("app/src/main/AndroidManifest.xml bulunamadi!")

    content = manifest_path.read_text(encoding="utf-8")
    modified = False

    for act_name in ["HardwareAutoCameraActivity", "NaturalRawCameraActivity"]:
        pattern = re.compile(
            rf'(<activity[^>]*android:name="[^"]*{act_name}"[^>]*?)(\s*/>)',
            re.DOTALL,
        )

        def repl(m: re.Match) -> str:
            nonlocal modified
            body = m.group(1)
            end = m.group(2)
            if "android:configChanges=" not in body:
                modified = True
                body += '\n            android:configChanges="orientation|screenSize|screenLayout|keyboardHidden"'
            return body + end

        content = pattern.sub(repl, content)

    if modified:
        manifest_path.write_text(content, encoding="utf-8")
        print("[OK] AndroidManifest.xml 360 derece configChanges korumasi ile guncellendi.")
    else:
        print("[BILGI] AndroidManifest.xml zaten 360 derece configChanges korumasini iceriyor.")


if __name__ == "__main__":
    patch_manifest_360()
