"""Fetch pinned, standalone Paper plugins used by the Hill minigame adapters."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import tempfile
from urllib.request import Request, urlopen
from zipfile import BadZipFile, ZipFile

ROOT = Path(__file__).resolve().parents[1]
MANIFEST = ROOT / "server-assets/minigames/plugins.json"
# Plugins that earlier releases installed. Renaming the jar stops Paper loading it and keeps its data folder.
RETIRED = {"MinigamesCore"}


def digest(path):
    if not path.is_file():
        return None
    with path.open("rb") as f:
        return hashlib.sha256(f.read()).hexdigest()


def plugin_name(path):
    try:
        with ZipFile(path) as jar:
            for descriptor in ("plugin.yml", "paper-plugin.yml"):
                if descriptor in jar.namelist():
                    line = re.search(r"(?m)^name:\s*['\"]?([\w.-]+)", jar.read(descriptor).decode())
                    if line:
                        return line.group(1)
    except BadZipFile:
        return None
    return None


def stage(destination, stream, expected):
    with tempfile.NamedTemporaryFile(dir=destination.parent, delete=False) as output:
        tmp = Path(output.name)
        try:
            shutil.copyfileobj(stream, output)
            output.flush()
        except BaseException:
            output.close()
            tmp.unlink(missing_ok=True)
            raise
    try:
        if digest(tmp) != expected:
            raise ValueError(f"Digest mismatch for {destination.name}")
        tmp.chmod(0o644)
        os.replace(tmp, destination)
    finally:
        tmp.unlink(missing_ok=True)


def install(plugins, offline):
    cache = ROOT / "runtime/minigame-libs"
    cache.mkdir(parents=True, exist_ok=True)
    entries = json.loads(MANIFEST.read_text())
    for entry in entries:
        jar = cache / entry["file"]
        if digest(jar) == entry["sha256"]:
            continue
        if offline:
            raise ValueError(f"Missing verified {jar.name} in {cache}")
        request = Request(entry["url"], headers={"User-Agent": "Hill175-Minigame-Installer/1.0"})
        with urlopen(request, timeout=45) as download:
            stage(jar, download, entry["sha256"])
    if plugins is None:
        return
    plugins.mkdir(parents=True, exist_ok=True)
    installed = []
    for path in plugins.glob("*.jar"):
        name = plugin_name(path)
        if name in RETIRED:
            os.replace(path, path.with_name(path.name + ".retired"))
            print(f"Retired {path.name}")
        else:
            installed.append((path, name))
    targets = []
    for entry in entries:
        matches = [p for p, name in installed if name == entry["name"]]
        if len(matches) > 1:
            raise ValueError(f"Multiple installed copies of {entry['name']} in {plugins}")
        target = matches[0] if matches else plugins / entry["file"]
        if target.exists() and digest(target) != entry["sha256"]:
            raise ValueError(f"{target} already contains a different build. Preserve it before changing versions.")
        targets.append((entry, target))
    for entry, target in targets:
        if not target.exists():
            with (cache / entry["file"]).open("rb") as cached:
                stage(target, cached, entry["sha256"])
            print(f"Installed {target.name}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--plugins", type=Path)
    parser.add_argument("--offline", action="store_true")
    args = parser.parse_args()
    install(args.plugins, args.offline)
