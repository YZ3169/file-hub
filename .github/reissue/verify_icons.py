"""Verify the relinked MSI, ZIP, and their embedded application artwork on Windows."""
import ctypes
import hashlib
import io
import os
import shutil
from pathlib import Path
import struct
import subprocess
import tempfile
from xml.etree import ElementTree
from zipfile import ZipFile
from ctypes import wintypes

ROOT = Path.cwd()
DIST = ROOT / "build/desktop/dist"
NAME = "FileHub-1.1.1"
WIX = Path(os.environ["RUNNER_TEMP"]) / "wix314"
JAR = "file-hub-1.1.1.jar"


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def icon_frames(executable):
    dll = ctypes.WinDLL("kernel32", use_last_error=True)
    pointer = ctypes.c_void_p
    callback = ctypes.WINFUNCTYPE(wintypes.BOOL, pointer, pointer, pointer, wintypes.LPARAM)
    definitions = {
        "LoadLibraryExW": (pointer, [wintypes.LPCWSTR, pointer, wintypes.DWORD]),
        "EnumResourceNamesW": (wintypes.BOOL, [pointer, pointer, callback, wintypes.LPARAM]),
        "FindResourceW": (pointer, [pointer, pointer, pointer]),
        "SizeofResource": (wintypes.DWORD, [pointer, pointer]),
        "LoadResource": (pointer, [pointer, pointer]),
        "LockResource": (pointer, [pointer]),
        "FreeLibrary": (wintypes.BOOL, [pointer]),
    }
    for name, (result, args) in definitions.items():
        method = getattr(dll, name)
        method.restype, method.argtypes = result, args
    module = dll.LoadLibraryExW(str(executable), None, 2)
    if not module:
        raise ctypes.WinError(ctypes.get_last_error())

    def resource(kind, ordinal):
        ref = dll.FindResourceW(module, ordinal, kind)
        if not ref:
            raise ctypes.WinError(ctypes.get_last_error())
        return ctypes.string_at(dll.LockResource(dll.LoadResource(module, ref)), dll.SizeofResource(module, ref))

    groups = []

    @callback
    def collect(_handle, _type, name, _unused):
        groups.append(name)
        return True

    try:
        if not dll.EnumResourceNamesW(module, 14, collect, 0):
            raise ctypes.WinError(ctypes.get_last_error())
        result = []
        for ident in groups:
            group = resource(14, ident)
            count = struct.unpack_from("<H", group, 4)[0]
            frames = [resource(3, struct.unpack_from("<H", group, 6 + 14*n + 12)[0]) for n in range(count)]
            result.append(sorted(frames))
        return result
    finally:
        dll.FreeLibrary(module)


def check():
    ico = (ROOT / "desktop-shell/FileHub.ico").read_bytes()
    count = struct.unpack_from("<H", ico, 4)[0]
    assert count == 9
    entries = [struct.unpack_from("<II", ico, 6 + 16*n + 8) for n in range(count)]
    artwork = sorted(ico[offset:offset+size] for size, offset in entries)
    assert hashlib.sha256(ico).hexdigest() == os.environ["ICON_SHA256"]
    web = ROOT / "web/public"
    svg, png = [(web / name).read_bytes() for name in ("favicon.svg", "app-icon.png")]
    cache_key = b"favicon.svg?v=" + hashlib.sha256(svg).hexdigest()[:10].encode()
    msi = DIST / (NAME + ".msi")
    portable = DIST / (NAME + "-portable.zip")
    with tempfile.TemporaryDirectory(dir=os.environ["RUNNER_TEMP"]) as working:
        work = Path(working)
        with ZipFile(portable) as archive:
            assert archive.testzip() is None, "ZIP integrity check failed"
            expected = {}
            paths = {n.replace("\\", "/"): n for n in archive.namelist()}
            for name in ("FileHub.exe", "FileHubBackend.exe", "app/" + JAR):
                file = work / Path(name).name
                with archive.open(paths["FileHub/" + name]) as data, file.open("wb") as output:
                    shutil.copyfileobj(data, output)
                expected[file.name] = digest(file)
                if file.suffix == ".exe":
                    assert artwork in icon_frames(file), "Wrong embedded icon: " + name
                else:
                    with ZipFile(file) as jar:
                        base = "BOOT-INF/classes/static/"
                        assert jar.read(base + "app-icon.png") == png
                        assert jar.read(base + "favicon.svg") == svg
                        for page in ("index.html", "download.html"):
                            assert cache_key in jar.read(base + page)
                        assert b"Implementation-Version: 1.1.1" in jar.read("META-INF/MANIFEST.MF")
        extracted = work / "msi"
        decompiled = work / "installer.wxs"
        subprocess.run([str(WIX / "dark.exe"), "-nologo", "-x", str(extracted), "-o", str(decompiled), str(msi)], check=True)
        doc = ElementTree.parse(decompiled)
        ns = {"w": "http://schemas.microsoft.com/wix/2006/wi"}
        product = doc.find("w:Product", ns)
        assert product is not None and product.get("Version") == "1.1.1"
        for name, checksum in expected.items():
            matches = [f for f in doc.findall(".//w:File", ns) if name in (f.get("Name"), f.get("LongName"))]
            assert len(matches) == 1, "Missing or ambiguous MSI File record: " + name
            item = matches[0]
            options = [extracted / "File" / item.get("Id"), Path(item.get("Source", ""))]
            options.extend(extracted.rglob(item.get("Id")))
            assert any(p.is_file() and digest(p) == checksum for p in options), "MSI payload differs from ZIP: " + name
    print("Validated all nine icon frames in both Windows executables. Verified MSI and ZIP executable and JAR hashes, web artwork, tray PNG and version.", flush=True)


if __name__ == "__main__":
    check()
