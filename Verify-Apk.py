"""Offline checks of a built APK: variant identity (generic, phone-household, firetv), speech model and ONNX Runtime,
fonts and licences, private-fixture exclusion, signing identity, ABI/ELF class and 16 KB ELF64 alignment."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import struct
import subprocess
import sys
import zipfile


def _read_uleb128(data: bytes, pos: int) -> tuple[int, int]:
    result = 0
    shift = 0
    while True:
        b = data[pos]
        pos += 1
        result |= (b & 0x7F) << shift
        if not (b & 0x80):
            return result, pos
        shift += 7


def _dex_buildconfig(dex_blobs: list[bytes]) -> dict[str, object]:
    """Read static field initializers from Ldev/homescreenreader/BuildConfig; directly from DEX bytes."""
    for data in dex_blobs:
        if b"Ldev/homescreenreader/BuildConfig;" not in data:
            continue
        if len(data) < 112 or data[:4] != b"dex\n":
            continue
        string_ids_size, string_ids_off = struct.unpack_from("<II", data, 56)
        type_ids_size, type_ids_off = struct.unpack_from("<II", data, 64)
        field_ids_size, field_ids_off = struct.unpack_from("<II", data, 80)
        class_defs_size, class_defs_off = struct.unpack_from("<II", data, 96)

        def get_string(idx: int) -> str:
            off = struct.unpack_from("<I", data, string_ids_off + idx * 4)[0]
            _, pos = _read_uleb128(data, off)
            end = data.index(0, pos)
            return data[pos:end].decode("utf-8", errors="replace")

        def get_type(idx: int) -> str:
            sidx = struct.unpack_from("<I", data, type_ids_off + idx * 4)[0]
            return get_string(sidx)

        for i in range(class_defs_size):
            c_off = class_defs_off + i * 32
            class_idx = struct.unpack_from("<I", data, c_off)[0]
            if get_type(class_idx) != "Ldev/homescreenreader/BuildConfig;":
                continue
            class_data_off = struct.unpack_from("<I", data, c_off + 24)[0]
            static_values_off = struct.unpack_from("<I", data, c_off + 28)[0]
            if class_data_off == 0 or static_values_off == 0:
                return {}
            pos = class_data_off
            static_fields_size, pos = _read_uleb128(data, pos)
            _inst, pos = _read_uleb128(data, pos)
            _dir, pos = _read_uleb128(data, pos)
            _virt, pos = _read_uleb128(data, pos)
            fields: list[tuple[str, str]] = []
            field_idx = 0
            for _ in range(static_fields_size):
                diff, pos = _read_uleb128(data, pos)
                _acc, pos = _read_uleb128(data, pos)
                field_idx += diff
                _cls, type_idx, name_idx = struct.unpack_from("<HHI", data, field_ids_off + field_idx * 8)
                fields.append((get_string(name_idx), get_type(type_idx)))
            vpos = static_values_off
            arr_size, vpos = _read_uleb128(data, vpos)
            values: dict[str, object] = {}
            for j in range(arr_size):
                header = data[vpos]
                vpos += 1
                val_type = header & 0x1F
                val_arg = (header >> 5) & 0x7
                if val_type == 0x1F:  # VALUE_BOOLEAN
                    if j < len(fields):
                        values[fields[j][0]] = bool(val_arg)
                elif val_type == 0x1E:  # VALUE_NULL
                    if j < len(fields):
                        values[fields[j][0]] = None
                elif val_type == 0x17:  # VALUE_STRING
                    nbytes = val_arg + 1
                    sidx = int.from_bytes(data[vpos:vpos + nbytes], "little", signed=False)
                    vpos += nbytes
                    if j < len(fields):
                        values[fields[j][0]] = get_string(sidx)
                elif val_type in (0x00, 0x02, 0x04, 0x06):  # signed integer primitives
                    nbytes = val_arg + 1
                    ival = int.from_bytes(data[vpos:vpos + nbytes], "little", signed=True)
                    vpos += nbytes
                    if j < len(fields):
                        values[fields[j][0]] = ival
                elif val_type in (0x03, 0x10, 0x11, 0x18, 0x19, 0x1A, 0x1B):
                    vpos += val_arg + 1
                else:
                    break
            return values
    return {}


def _parse_axml_manifest(manifest: bytes) -> dict[str, object]:
    """Parse package name and minSdkVersion directly from Android binary XML (AXML)."""
    if len(manifest) < 8:
        raise AssertionError("AndroidManifest.xml is truncated")
    res_type, hdr_size, total_size = struct.unpack_from("<HHI", manifest, 0)
    if res_type != 0x0003:
        raise AssertionError(f"AndroidManifest.xml is not binary AXML (type=0x{res_type:04x})")
    strings: list[str] = []
    res_ids: list[int] = []
    package_name: str | None = None
    min_sdk: int | None = None
    pos = hdr_size
    limit = min(len(manifest), total_size)
    while pos + 8 <= limit:
        ctype, chdr, csize = struct.unpack_from("<HHI", manifest, pos)
        if csize < 8 or pos + csize > limit:
            break
        if ctype == 0x0001:  # RES_STRING_POOL_TYPE
            str_count, _style_count, flags, strings_start, _styles_start = struct.unpack_from("<IIIII", manifest, pos + 8)
            is_utf8 = bool(flags & (1 << 8))
            offsets_base = pos + chdr
            data_base = pos + strings_start
            for i in range(str_count):
                off = struct.unpack_from("<I", manifest, offsets_base + i * 4)[0]
                spos = data_base + off
                if is_utf8:
                    # UTF-16 char length (1 or 2 bytes) then UTF-8 byte length (1 or 2 bytes)
                    b0 = manifest[spos]
                    spos += 2 if (b0 & 0x80) else 1
                    b1 = manifest[spos]
                    if b1 & 0x80:
                        blen = ((b1 & 0x7F) << 8) | manifest[spos + 1]
                        spos += 2
                    else:
                        blen = b1
                        spos += 1
                    strings.append(manifest[spos:spos + blen].decode("utf-8", errors="replace"))
                else:
                    u0 = struct.unpack_from("<H", manifest, spos)[0]
                    if u0 & 0x8000:
                        u1 = struct.unpack_from("<H", manifest, spos + 2)[0]
                        clen = ((u0 & 0x7FFF) << 16) | u1
                        spos += 4
                    else:
                        clen = u0
                        spos += 2
                    strings.append(manifest[spos:spos + clen * 2].decode("utf-16le", errors="replace"))
        elif ctype == 0x0180:  # RES_XML_RESOURCE_MAP_TYPE
            count = (csize - chdr) // 4
            res_ids = list(struct.unpack_from(f"<{count}I", manifest, pos + chdr))
        elif ctype == 0x0102:  # RES_XML_START_ELEMENT_TYPE
            _ns, name_idx, attr_start, attr_size, attr_count = struct.unpack_from("<IIHHH", manifest, pos + chdr)
            tag_name = strings[name_idx] if 0 <= name_idx < len(strings) else ""
            attr_base = pos + chdr + attr_start
            for i in range(attr_count):
                aoff = attr_base + i * attr_size
                _ans, aname_idx, araw_idx, _tv_size, _tv_res0, tv_type, tv_data = struct.unpack_from("<IIIHBBI", manifest, aoff)
                aname = strings[aname_idx] if 0 <= aname_idx < len(strings) else ""
                ares = res_ids[aname_idx] if 0 <= aname_idx < len(res_ids) else 0
                if tag_name == "manifest" and aname == "package":
                    if 0 <= araw_idx < len(strings):
                        package_name = strings[araw_idx]
                    elif tv_type == 0x03 and 0 <= tv_data < len(strings):
                        package_name = strings[tv_data]
                elif tag_name == "uses-sdk" and (aname == "minSdkVersion" or ares == 0x0101020C):
                    if tv_type in (0x10, 0x11):  # TYPE_INT_DEC / TYPE_INT_HEX
                        min_sdk = tv_data
        pos += csize
    return {"package": package_name, "min_sdk": min_sdk}


def _find_java() -> str | None:
    java_home = os.environ.get("JAVA_HOME")
    if java_home:
        for name in ("java.exe", "java"):
            cand = Path(java_home) / "bin" / name
            if cand.is_file():
                return str(cand)
    return shutil.which("java")


def _find_apksigner_cmd() -> list[str] | None:
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    if sdk:
        bt = Path(sdk) / "build-tools"
        if bt.is_dir():
            java = _find_java()
            for d in sorted(bt.iterdir(), reverse=True):
                jar = d / "lib" / "apksigner.jar"
                if jar.is_file() and java:
                    return [java, "-jar", str(jar)]
                for name in ("apksigner.bat", "apksigner"):
                    cand = d / name
                    if cand.is_file():
                        return [str(cand)]
    found = shutil.which("apksigner") or shutil.which("apksigner.bat")
    if found:
        return [found]
    return None


def _verify_signature(apk: Path, expected_signer: str | None = None) -> str:
    cmd = _find_apksigner_cmd()
    if not cmd:
        raise AssertionError("apksigner not found; refusing to verify APK without signature check (set ANDROID_HOME/JAVA_HOME or install Android build-tools)")
    proc = subprocess.run([*cmd, "verify", "--print-certs", str(apk)], capture_output=True, text=True)
    if proc.returncode != 0:
        raise AssertionError(f"apksigner verify failed: {proc.stderr.strip() or proc.stdout.strip()}")
    signer_sha256: str | None = None
    for line in proc.stdout.splitlines():
        if "certificate SHA-256 digest:" in line:
            signer_sha256 = line.split(":", 1)[1].strip().replace(":", "").lower()
            break
    if not signer_sha256 or len(signer_sha256) != 64:
        raise AssertionError(f"apksigner did not report a valid certificate SHA-256 digest: {proc.stdout.strip()}")
    if expected_signer is not None:
        want = expected_signer.replace(":", "").strip().lower()
        assert signer_sha256 == want, f"signer SHA-256 mismatch: got {signer_sha256}, expected {want}"
    return signer_sha256


def verify_apk(apk: Path, variant: str = "generic", expected_signer: str | None = None, public: bool = False) -> dict:
    assert variant in ("generic", "phone-household", "firetv"), f"unknown variant: {variant}"
    expected_model = "98c3918f0c5ee620e9fc894cafc50cbb925bdddb1f153c959c1568d2319228ba"
    with zipfile.ZipFile(apk) as z:
        names = z.namelist()
        standalone = "assets/models/quartznet15x5-en.int8.onnx" in names
        if standalone:
            assert variant == "generic", f"standalone model is only allowed in generic builds, not {variant}"
            model = z.read("assets/models/quartznet15x5-en.int8.onnx")
            assert hashlib.sha256(model).hexdigest() == expected_model
            assert z.getinfo("assets/models/quartznet15x5-en.int8.onnx").compress_type == zipfile.ZIP_STORED, "model must be stored uncompressed"
        else:
            assert not any(n.startswith("assets/models/") for n in names), "the default build carries no model"
            assert not any("onnxruntime" in n for n in names if n.endswith(".so")), "the default build carries no ONNX Runtime"
            assert apk.stat().st_size < 40_000_000, "the default build should be small"
        assert not any(n.startswith("assets/models/") and n.endswith(".bin") for n in names), "whisper model must be gone"

        fonts = {
            "Literata-Regular.ttf": "0390890de9bb9d5862a6ba4125b82c61792ccc3d66b63e73eee75c1a16fcd208",
            "Literata-Italic.ttf": "198f70cc9a17bab578553fa274b81984d58c440efe26bc06f1d841c194b6691a",
            "Literata-SemiBold.ttf": "ee8f9413ebc974e1c1cfc76f6bdb9d08ddaadc66eeddd7320a65f8c581284d6d",
        }
        for name, expected in fonts.items():
            assert hashlib.sha256(z.read("assets/fonts/" + name)).hexdigest() == expected, name

        assert b"SIL OPEN FONT LICENSE" in z.read("assets/licenses/Literata-OFL.txt")
        assert b"Apache License" in z.read("assets/licenses/android-pagecurl.txt")
        assert b"Attribution 4.0 International" in z.read("assets/licenses/quartznet-model-CC-BY-4.0.txt")
        assert b"Microsoft Corporation" in z.read("assets/licenses/onnxruntime-MIT.txt")

        forbidden = ("test-fixtures/", "test-results/", "fixture.epub", "fixture.zip", "11-22-63", "11_22_63")
        assert not any(any(x in n.lower() for x in forbidden) for n in names)
        assert not any(n.startswith("assets/") and n.lower().endswith((".epub", ".mobi", ".azw3", ".m4b", ".mp3", ".zip")) for n in names)

        dex_blobs = [z.read(name) for name in names if name.endswith(".dex")]
        for data in dex_blobs:
            assert not any(test in data for test in (b"ReaderInstrumentation", b"TestDocuments", b"BookishChecks", b"CurlChecks"))

        manifest = z.read("AndroidManifest.xml")
        manifest_info = _parse_axml_manifest(manifest)
        expected_min_sdk = 30 if variant == "firetv" else 35
        assert manifest_info["package"] == "dev.homescreenreader", f"manifest package mismatch: {manifest_info['package']!r}"
        assert manifest_info["min_sdk"] == expected_min_sdk, f"minSdk mismatch for {variant}: got {manifest_info['min_sdk']}, expected {expected_min_sdk}"

        has_leanback = ("LEANBACK_LAUNCHER".encode("utf-16le") in manifest) or (b"LEANBACK_LAUNCHER" in manifest)
        has_net_sec = ("networkSecurityConfig".encode("utf-16le") in manifest) or (b"networkSecurityConfig" in manifest)
        has_hh_crt = "res/raw/household.crt" in names
        has_hh_xml = "res/xml/household_network.xml" in names
        bc = _dex_buildconfig(dex_blobs)
        assert bc, "Ldev/homescreenreader/BuildConfig; missing or empty in DEX"
        assert bc.get("APPLICATION_ID") == "dev.homescreenreader", f"BuildConfig.APPLICATION_ID mismatch: {bc.get('APPLICATION_ID')!r}"
        assert "DEFAULT_SERVER" in bc and isinstance(bc.get("DEFAULT_SERVER"), str), f"BuildConfig.DEFAULT_SERVER missing: {bc}"
        if variant == "generic":
            assert bc.get("HOUSEHOLD_LINK") is False, f"expected HOUSEHOLD_LINK=false, got {bc}"
            assert bc.get("TV_BUILD") is False, f"expected TV_BUILD=false, got {bc}"
            if public:
                assert bc.get("DEFAULT_SERVER") == "", f"public generic APK must have empty DEFAULT_SERVER, got {bc.get('DEFAULT_SERVER')!r}"
        elif variant == "phone-household":
            assert bc.get("HOUSEHOLD_LINK") is True, f"expected HOUSEHOLD_LINK=true, got {bc}"
            assert bc.get("TV_BUILD") is False, f"expected TV_BUILD=false, got {bc}"
            assert bc.get("DEFAULT_SERVER"), f"phone-household APK must have non-empty DEFAULT_SERVER, got {bc.get('DEFAULT_SERVER')!r}"
        elif variant == "firetv":
            assert bc.get("HOUSEHOLD_LINK") is True, f"expected HOUSEHOLD_LINK=true, got {bc}"
            assert bc.get("TV_BUILD") is True, f"expected TV_BUILD=true, got {bc}"
            assert bc.get("DEFAULT_SERVER"), f"firetv APK must have non-empty DEFAULT_SERVER, got {bc.get('DEFAULT_SERVER')!r}"

        if variant == "generic":
            assert not has_hh_crt and not has_hh_xml, "generic APK must not bundle household resources"
            assert not has_leanback, "generic APK must not declare LEANBACK_LAUNCHER"
        elif variant == "phone-household":
            assert has_hh_crt and has_hh_xml and has_net_sec, "phone-household APK is missing household cert/network config"
            assert not has_leanback, "phone-household APK must not declare LEANBACK_LAUNCHER"
        elif variant == "firetv":
            assert has_hh_crt and has_hh_xml and has_net_sec, "firetv APK is missing household cert/network config"
            assert has_leanback, "firetv APK must declare LEANBACK_LAUNCHER"

        native = [n for n in names if n.startswith("lib/") and n.endswith(".so")]
        expected_abis = {"armeabi-v7a", "arm64-v8a", "x86_64"} if variant == "firetv" else {"arm64-v8a", "x86_64"}
        actual_abis = {n.split("/")[1] for n in native}
        assert actual_abis == expected_abis, f"ABI mismatch for {variant}: got {actual_abis}, expected {expected_abis}"
        if standalone:
            assert all(any(n.endswith("/libonnxruntime.so") and n.startswith(f"lib/{abi}/") for n in native) for abi in ("arm64-v8a", "x86_64"))
        assert not any(n.endswith("/libwhisper.so") or n.endswith("/libggml.so") for n in native)

        for name in native:
            abi = name.split("/")[1]
            data = z.read(name)
            if abi == "armeabi-v7a":
                assert data[:6] == b"\x7fELF\x01\x01", f"expected ELF32 for {name}"
                offset = struct.unpack_from("<I", data, 28)[0]
                entry_size, count = struct.unpack_from("<HH", data, 42)
                for i in range(count):
                    header = offset + i * entry_size
                    if struct.unpack_from("<I", data, header)[0] == 1:
                        assert struct.unpack_from("<I", data, header + 28)[0] >= 4096, name
            else:
                assert data[:6] == b"\x7fELF\x02\x01", f"expected ELF64 for {name}"
                offset = struct.unpack_from("<Q", data, 32)[0]
                entry_size, count = struct.unpack_from("<HH", data, 54)
                for i in range(count):
                    header = offset + i * entry_size
                    if struct.unpack_from("<I", data, header)[0] == 1:
                        assert struct.unpack_from("<Q", data, header + 48)[0] >= 16384, name

    signer_sha256 = _verify_signature(apk, expected_signer=expected_signer)
    with apk.open("rb") as fh:
        apk_sha256 = hashlib.file_digest(fh, "sha256").hexdigest()
    return {
        "apk": str(apk),
        "variant": variant,
        "bytes": apk.stat().st_size,
        "sha256": apk_sha256,
        "signer_sha256": signer_sha256,
        "edition": "standalone" if standalone else "server",
        "application_id": manifest_info["package"],
        "min_sdk": manifest_info["min_sdk"],
        "build_config": bc,
        "household_resources": has_hh_crt and has_hh_xml,
        "leanback_launcher": has_leanback,
        "model_sha256": expected_model if standalone else None,
        "native_libraries": native,
        "literata_fonts": "PASS (pinned hashes and bundled OFL license)",
        "licenses": [n for n in names if n.startswith("assets/licenses/")],
        "private_fixture_and_test_code_check": "PASS",
        "native_alignment": "PASS",
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Verify built UnisonReader APK variant and integrity.")
    parser.add_argument("apk", nargs="?", default="app/build/outputs/apk/debug/app-debug.apk")
    parser.add_argument("--variant", choices=("generic", "phone-household", "firetv"), default="generic")
    parser.add_argument("--expected-signer", default=None, help="Expected signing certificate SHA-256 hex digest")
    parser.add_argument("--public", action="store_true", help="Require empty DEFAULT_SERVER for generic public builds")
    args = parser.parse_args(argv)
    print(json.dumps(verify_apk(Path(args.apk), variant=args.variant, expected_signer=args.expected_signer, public=args.public), indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
