import pathlib


def patch_rust_analyzer() -> None:
    mod_path = pathlib.Path("isp_core/src/pipeline/mod.rs")
    mod_code = mod_path.read_text(encoding="utf-8")

    additions = []
    for mod_name in ["perf", "analyzer", "night", "portrait"]:
        if f"mod {mod_name};" not in mod_code:
            additions.append(f"pub mod {mod_name};")

    if additions:
        mod_code = "\n".join(additions) + "\n" + mod_code
        mod_path.write_text(mod_code, encoding="utf-8")
        print(f"[OK] isp_core/src/pipeline/mod.rs guncellendi: {', '.join(additions)}")
    else:
        print("[BILGI] isp_core/src/pipeline/mod.rs zaten tum Faz 9C modullerini iceriyor.")

    lib_path = pathlib.Path("isp_core/src/lib.rs")
    lib_code = lib_path.read_text(encoding="utf-8")

    if "mod jni_faz7;" not in lib_code:
        if "mod pipeline;" in lib_code and "pub mod pipeline;" not in lib_code:
            lib_code = lib_code.replace("mod pipeline;", "pub mod pipeline;", 1)
        lib_code = lib_code.rstrip() + "\n\nmod jni_faz7;\n"
        lib_path.write_text(lib_code, encoding="utf-8")
        print("[OK] isp_core/src/lib.rs dosyasina mod jni_faz7 eklendi.")
    else:
        print("[BILGI] isp_core/src/lib.rs zaten mod jni_faz7 iceriyor.")


if __name__ == "__main__":
    patch_rust_analyzer()
