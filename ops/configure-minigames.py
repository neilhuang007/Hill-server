"""Prepare the dedicated school LAN Paper runtime from the hub's pinned files."""

import argparse
import importlib.util
from pathlib import Path


OPS = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("install_bedrock", OPS / "install-bedrock.py")
bedrock = importlib.util.module_from_spec(spec)
spec.loader.exec_module(bedrock)
spec = importlib.util.spec_from_file_location("offline_java", OPS / "configure-offline-java.py")
properties = importlib.util.module_from_spec(spec)
spec.loader.exec_module(properties)

LAN = "10.99.47.102"
JAVA_PORT = 25568
BEDROCK_PORT = 19134


def set_values(path, values):
    before = path.read_text(encoding="utf-8") if path.exists() else ""
    after = before
    for name, value in values.items():
        after = properties.setting(after, name, value)
    if before != after:
        bedrock.atomic_write(path, after.lstrip("\n").encode())


def endpoints(shared):
    return {
        "HILL175_MINIGAMES_DIR": str(shared),
        "HILL175_MINIGAMES_JAVA_HOST": "java.thehill.org",
        "HILL175_MINIGAMES_JAVA_PORT": str(JAVA_PORT),
        "HILL175_MINIGAMES_BEDROCK_HOST": "bedrock.thehill.org",
        "HILL175_MINIGAMES_BEDROCK_PORT": str(BEDROCK_PORT),
        "HILL175_HUB_JAVA_HOST": "java.thehill.org",
        "HILL175_HUB_JAVA_PORT": "25565",
        "HILL175_HUB_BEDROCK_HOST": "bedrock.thehill.org",
        "HILL175_HUB_BEDROCK_PORT": "19132",
    }


def preflight(hub, target, jar, paper):
    manifest = bedrock.load_manifest()
    bedrock.preflight(target, manifest)
    pin = dict(line.split("=", 1) for line in
               (OPS.parent / "server-assets/server-binaries.env").read_text().splitlines()
               if line and not line.startswith("#"))["PAPER_SHA256"]
    if bedrock.file_digest(paper) != pin:
        raise ValueError("The supplied hub Paper jar differs from the pinned server binary")
    artifacts = []
    for artifact in manifest["artifacts"]:
        source = bedrock.cache_path(hub, artifact)
        bedrock.validate_artifact(source, artifact)
        artifacts.append((source, bedrock.cache_path(target, artifact)))
    if bedrock.plugin_name(jar) != "HillMinigames":
        raise ValueError("The backend jar must declare HillMinigames")
    return manifest, artifacts


def configure(hub, target, online_mode, jar, paper):
    manifest, artifacts = preflight(hub, target, jar, paper)
    shared = target.parent / "hill175-minigames-admission"
    if shared.is_symlink():
        raise ValueError("The minigame admission directory cannot be a symlink")
    shared.mkdir(mode=0o700, exist_ok=True)
    shared.chmod(0o700)
    bedrock.atomic_write(bedrock.safe_path(target, "endpoints.env"),
                         "".join(f"{key}={value}\n" for key, value in endpoints(shared).items()).encode())
    for source, destination in artifacts:
        copy_if_changed(source, destination)
    copy_if_changed(paper, bedrock.safe_path(target, "paper.jar"))
    copy_if_changed(jar, bedrock.safe_path(target, "plugins/HillMinigames.jar"))
    copy_if_changed(OPS / "check-minigame-access.py", bedrock.safe_path(target, "check-access.py"))

    set_values(bedrock.safe_path(target, "server.properties"), {
        "server-ip": LAN,
        "server-port": str(JAVA_PORT),
        "online-mode": online_mode,
        "enforce-secure-profile": "false",
        "accepts-transfers": "true",
        "white-list": "true",
        "enforce-whitelist": "true",
        "hide-online-players": "true",
        "motd": "The Hill School Minigames",
        "enable-rcon": "false",
        "enable-query": "false",
        "pvp": "true",
        "gamemode": "adventure",
        "spawn-protection": "0",
        "pause-when-empty-seconds": "-1",
        "view-distance": "6",
        "simulation-distance": "4",
    })
    for name, contents in (("eula.txt", b"eula=true\n"),
                           ("whitelist.json", b"[]\n"), ("ops.json", b"[]\n")):
        path = bedrock.safe_path(target, name)
        if not path.exists():
            bedrock.atomic_write(path, contents)
    bedrock.install(target, manifest, BEDROCK_PORT, LAN)


def copy_if_changed(source, destination):
    if not destination.exists() or bedrock.file_digest(source) != bedrock.file_digest(destination):
        bedrock.atomic_write(destination, source.read_bytes())


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("hub", type=Path)
    parser.add_argument("backend", type=Path)
    parser.add_argument("jar", type=Path)
    parser.add_argument("paper", type=Path)
    parser.add_argument("online_mode", choices=["false", "true"])
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    if args.check:
        preflight(args.hub, args.backend, args.jar, args.paper)
    else:
        configure(args.hub, args.backend, args.online_mode, args.jar, args.paper)
