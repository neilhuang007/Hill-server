"""Build both editions with a JDK, Go, Pillow and fonttools[woff]. Windows packaging uses jpackage on Windows."""

import hashlib
import json
import os
from pathlib import Path
import plistlib
import shutil
import stat
import struct
import subprocess
import tarfile
import tempfile
from urllib.request import urlopen
import zipfile
from fontTools.ttLib import TTFont
from PIL import Image, ImageDraw


HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
OUT = ROOT / "build" / "hill-client"
VERSION_HASH = "5d60a1dceaec1b87c0e0482536ed93cc38aed256"
VERSION_URL = f"https://piston-meta.mojang.com/v1/packages/{VERSION_HASH}/26.2.json"
SYSTEMS = ("osx", "windows", "linux")
FEATURES = {"has_quick_plays_support", "is_quick_play_multiplayer"}
JAVA_RELEASE = "25.0.5.1"
JAVA_MAC = {
    "arm64": ("aarch64", "70adbb3ce5cf924c8b60dd84272fdd5fba6d021014aa0c1f5cf66a198bd270c5"),
    "amd64": ("x64", "fac7e81bba96b45cfc3381dbc8bbca6ffd129e3e30aed70493245b61dde7d639"),
}
JAVA_WINDOWS_SHA256 = "3260a1b9899f30ac80d737daafc053042c525249f52d066101fbf81d78d73f25"


def read_metadata(url, digest):
    with urlopen(url, timeout=60) as response:
        data = response.read()
    if hashlib.sha1(data).hexdigest() != digest:
        raise ValueError(f"Metadata checksum mismatch for {url}")
    return json.loads(data)


def allowed(entry, system):
    if "rules" not in entry:
        return True
    result = False
    for rule in entry["rules"]:
        os_rule = rule.get("os", {})
        if os_rule.get("name", system) != system or os_rule.get("arch") == "x86":
            continue
        if any((key in FEATURES) != value for key, value in rule.get("features", {}).items()):
            continue
        result = rule["action"] == "allow"
    return result


def arguments(entries, system):
    values = []
    for entry in entries:
        if isinstance(entry, str):
            values.append(entry)
        elif allowed(entry, system):
            value = entry["value"]
            values.extend(value if isinstance(value, list) else [value])
    return values


def write_resources(staging, version, assets):
    def file_row(role, path, obj):
        return "\t".join([role, path, str(obj["size"]), obj["sha1"], obj["url"]])

    listing = []
    for obj in sorted({v["hash"]: v for v in assets["objects"].values()}.values(),
                      key=lambda v: v["hash"]):
        suffix = f'{obj["hash"][:2]}/{obj["hash"]}'
        listing.append(file_row("data", "assets/objects/" + suffix, {
            **obj, "sha1": obj["hash"], "url": "https://resources.download.minecraft.net/" + suffix,
        }))
    index = version["assetIndex"]
    log = version["logging"]["client"]
    listing.append(file_row("data", f'assets/indexes/{index["id"]}.json', index))
    listing.append(file_row("data", "log-config.xml", log["file"]))
    (staging / "assets.tsv").write_text("\n".join(listing), encoding="utf-8")

    for system in SYSTEMS:
        libraries = [lib["downloads"]["artifact"] for lib in version["libraries"] if allowed(lib, system)]
        files = [file_row("jar", "libraries/" + lib["path"], lib) for lib in libraries]
        files.append(file_row("jar", "26.2.jar", version["downloads"]["client"]))
        (staging / f"{system}.tsv").write_text("\n".join(files), encoding="utf-8")
        args = arguments(version["arguments"]["jvm"], system)
        args.insert(0, log["argument"])
        args += [version["mainClass"], *arguments(version["arguments"]["game"], system)]
        (staging / f"{system}.args").write_text(
            "\n".join(args).replace("${assets_index_name}", index["id"]), encoding="utf-8")


def build_universal_launcher(tmp):
    # The fat Mach-O header points to two intact, page-aligned executables.
    slices = []
    for arch in JAVA_MAC:
        binary = tmp / arch
        env = dict(os.environ, GOOS="darwin", GOARCH=arch, CGO_ENABLED="0")
        subprocess.run(["go", "build", "-trimpath", "-ldflags=-s -w", "-o", str(binary),
                        str(HERE / "launch_darwin.go")], env=env, check=True)
        slices.append(binary.read_bytes())
    blob = bytearray(struct.pack(">II", 0xcafebabe, len(slices)) + bytes(20 * len(slices)))
    for i, binary in enumerate(slices):
        magic, cpu, subtype = struct.unpack_from("<III", binary)
        if magic != 0xfeedfacf:
            raise ValueError("Expected a 64 bit Mach-O executable")
        blob.extend(bytes(-len(blob) % (1 << 14)))
        struct.pack_into(">IIIII", blob, 8 + 20 * i, cpu, subtype, len(blob), len(binary), 14)
        blob.extend(binary)
    return bytes(blob)


def java_archive(name, digest):
    cache = OUT.parent / "hill-client-dependencies"
    cache.mkdir(exist_ok=True)
    path = cache / name
    if path.is_file() and hashlib.sha256(path.read_bytes()).hexdigest() == digest:
        return path
    url = f"https://github.com/adoptium/temurin25-binaries/releases/download/jdk-{JAVA_RELEASE}%2B2/{name}"
    with tempfile.NamedTemporaryFile(dir=cache, delete=False) as tmp:
        download = Path(tmp.name)
    try:
        with urlopen(url, timeout=90) as response, download.open("wb") as out:
            shutil.copyfileobj(response, out)
        if hashlib.sha256(download.read_bytes()).hexdigest() != digest:
            raise ValueError(f"Java checksum mismatch for {name}")
        download.replace(path)
    finally:
        download.unlink(missing_ok=True)
    return path


def add_to_app(bundle, path, data, mode):
    entry = zipfile.ZipInfo("Hill Minecraft.app/Contents/" + path)
    entry.create_system = 3
    entry.external_attr = mode << 16
    bundle.writestr(entry, data, compress_type=zipfile.ZIP_DEFLATED)


def package_mac(jar, tmp, launcher, archive_name):
    info = plistlib.dumps({
        "CFBundleIdentifier": "org.thehill.minecraft.launcher",
        "CFBundleName": "Hill Minecraft", "CFBundleExecutable": "HillMinecraft",
        "CFBundlePackageType": "APPL", "CFBundleInfoDictionaryVersion": "6.0",
        "CFBundleVersion": "2", "CFBundleShortVersionString": "26.2",
        "CFBundleIconFile": "Hill.icns",
        "LSApplicationCategoryType": "public.app-category.games",
        "LSMinimumSystemVersion": "13.0",
        "NSHighResolutionCapable": True,
    })
    archive = tmp / archive_name
    with zipfile.ZipFile(archive, "w") as bundle:
        add_to_app(bundle, "Info.plist", info, stat.S_IFREG | 0o644)
        add_to_app(bundle, "MacOS/HillMinecraft", launcher, stat.S_IFREG | 0o755)
        add_to_app(bundle, "Resources/Hill.icns", (tmp / "Hill.icns").read_bytes(), stat.S_IFREG | 0o644)
        add_to_app(bundle, "Resources/HillMinecraft.jar", jar.read_bytes(), stat.S_IFREG | 0o644)
        for arch, (vendor_arch, digest) in JAVA_MAC.items():
            name = f"OpenJDK25U-jre_{vendor_arch}_mac_hotspot_{JAVA_RELEASE}_2.tar.gz"
            with tarfile.open(java_archive(name, digest), "r:gz") as runtime:
                for member in runtime:
                    relative = member.name.partition("/")[2]
                    if not relative:
                        continue
                    path = f"Resources/java/{arch}.jre/{relative}"
                    if member.isdir():
                        add_to_app(bundle, path + "/", b"", stat.S_IFDIR | member.mode)
                    elif member.isfile():
                        add_to_app(bundle, path, runtime.extractfile(member).read(), stat.S_IFREG | member.mode)
                    else:
                        raise ValueError(f"Unexpected runtime entry {member.name}")
    os.replace(archive, OUT / archive.name)


def write_theme(staging, tmp):
    resources = ROOT / "src/main/resources"
    theme = staging / "theme"
    theme.mkdir()
    for family, source in [("Ten", "Minecraft-Tenv2.woff2"), ("Seven", "Minecraft-Seven_v2.woff"),
                           ("Noto", "NotoSans-Regular.woff2")]:
        # Swing reads SFNT fonts. Preserve the same outlines the website uses.
        with TTFont(resources / "auth/assets" / source) as font:
            font.flavor = None
            font.save(theme / (family + ".font"))
    shutil.copytree(resources / "META-INF/third-party-licenses/mojang-web-theme", theme / "licenses")
    # The 32 pixel gold H on blue is the public homepage favicon.
    icon = Image.new("RGB", (32, 32), "#213d4d")
    draw = ImageDraw.Draw(icon)
    for box in [(6, 5, 10, 26), (21, 5, 25, 26), (11, 14, 20, 18)]:
        draw.rectangle(box, fill="#e7c466")
    icon.save(theme / "hill.png")
    icon = icon.resize((1024, 1024), Image.Resampling.NEAREST)
    icon.save(tmp / "Hill.ico", sizes=[(16, 16), (32, 32), (48, 48), (256, 256)])
    icon.save(tmp / "Hill.icns")


def package_windows(editions, tmp):
    name = f"OpenJDK25U-jre_x64_windows_hotspot_{JAVA_RELEASE}_2.zip"
    unpacked = tmp / "windows-runtime"
    with zipfile.ZipFile(java_archive(name, JAVA_WINDOWS_SHA256)) as runtime:
        runtime.extractall(unpacked)
    runtime_home, = unpacked.iterdir()
    app_input = tmp / "windows-input"
    app_input.mkdir()
    general_jar = editions[0][1]
    shutil.copyfile(general_jar, app_input / "HillMinecraft.jar")
    dest = tmp / "windows-image"
    subprocess.run(["jpackage", "--type", "app-image", "--name", "Hill Minecraft",
                    "--dest", str(dest), "--input", str(app_input), "--main-jar", "HillMinecraft.jar",
                    "--main-class", "HillMinecraft", "--app-version", "26.2", "--icon", str(tmp / "Hill.ico"),
                    "--runtime-image", str(runtime_home)], check=True)
    app = dest / "Hill Minecraft"
    for prefix, jar in editions:
        shutil.copyfile(jar, app / "app/HillMinecraft.jar")
        archive = tmp / f"{prefix}-Windows.zip"
        with zipfile.ZipFile(archive, "w", compression=zipfile.ZIP_DEFLATED) as bundle:
            for path in sorted(app.rglob("*")):
                if path.is_file():
                    bundle.write(path, path.relative_to(dest))
        os.replace(archive, OUT / archive.name)
        print(OUT / archive.name, flush=True)


def main():
    version = read_metadata(VERSION_URL, VERSION_HASH)
    index = version["assetIndex"]
    assets = read_metadata(index["url"], index["sha1"])
    OUT.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=OUT.parent) as scratch:
        tmp = Path(scratch)
        staging = tmp / "jar"
        staging.mkdir()
        write_resources(staging, version, assets)
        write_theme(staging, tmp)
        subprocess.run(["javac", "--release", "17", "-encoding", "UTF-8", "-d", str(staging),
                        str(HERE / "HillMinecraft.java"), str(HERE / "LauncherWindow.java")], check=True)
        editions = [("HillMinecraft-Players", OUT / "HillMinecraft-Players.jar"),
                    ("HillMinecraft", OUT / "HillMinecraft.jar")]
        for prefix, jar in editions:
            if prefix == "HillMinecraft":
                (staging / "fixed-player.txt").write_text("Hillstaff\n", encoding="ascii")
            subprocess.run(["jar", "--create", "--file", str(jar), "--main-class", "HillMinecraft",
                            "-C", str(staging), "."], check=True)
        if os.name == "nt":
            package_windows(editions, tmp)
        launcher = build_universal_launcher(tmp)
        for prefix, jar in editions:
            archive_name = f"{prefix}-macOS.zip"
            package_mac(jar, tmp, launcher, archive_name)
            print(OUT / archive_name, flush=True)


if __name__ == "__main__":
    main()
