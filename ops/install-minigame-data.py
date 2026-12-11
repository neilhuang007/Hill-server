"""Install the minigame arenas, plugin settings and maps into a Paper runtime.

Run it while Paper is stopped: TNTRun and Spleef write their loaded arenas back to disk when they stop.

  python3 ops/install-minigame-data.py --runtime DIR [--maps DIR] [--backup DIR] [--check]

server-assets/minigames/arenas/<Plugin>/      copied into plugins/<Plugin>/; an "arenas" or "suelos" folder is replaced whole
server-assets/minigames/settings/<Plugin>.yml  the settings that differ from the plugin's defaults, one dotted key per line
--maps DIR    world folders that replace world-templates/minigames (Hill imports a changed map on the next start)
--backup DIR  where the replaced files are kept
--check       only report problems; change nothing (safe while Paper runs)
"""
import argparse
import filecmp
import re
import shutil
import sys
from pathlib import Path
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
ASSETS = ROOT / "server-assets/minigames"
WHOLE_FOLDERS = {"arenas", "suelos"}
WORLD_NAME = re.compile(r"^[a-z0-9_]+$")
KEY = re.compile(r"""^(?P<indent> *)(?P<key>'[^']*'|"[^"]*"|[^\s#'"\-][^:#]*?)[ \t]*:(?:[ \t]+(?P<rest>.*))?$""")


def split_comment(rest):
    """Splits an inline YAML value from its trailing comment."""
    if rest[:1] in ("'", '"'):
        quote, i = rest[0], 1
        while i < len(rest):
            if rest[i] == quote:
                if quote == "'" and rest[i + 1:i + 2] == "'":
                    i += 2
                    continue
                break
            i += 2 if quote == '"' and rest[i] == "\\" else 1
        tail = rest[i + 1:]
        cut = tail.find(" #")
        return (rest[:i + 1] + tail[:cut]).rstrip() if cut >= 0 else rest.rstrip(), tail[cut:] if cut >= 0 else ""
    cut = rest.find(" #")
    return (rest[:cut].rstrip(), rest[cut:]) if cut >= 0 else (rest.rstrip(), "")


def entries(lines):
    """Maps each dotted key to (line, end of its block, indent, key text, inline value, comment)."""
    found, stack = {}, []
    for i, line in enumerate(lines):
        stripped = line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        match = KEY.match(line)
        if not match:
            continue
        indent = len(match["indent"])
        while stack and stack[-1][0] >= indent:
            stack.pop()
        key = match["key"].strip()
        path = ".".join([k for _, k in stack] + [key.strip("'\"")])
        end = i + 1
        while end < len(lines):
            text = lines[end].strip()
            depth = len(lines[end]) - len(lines[end].lstrip(" "))
            if text and not text.startswith("#") and (depth < indent or (depth == indent and not text.startswith("-"))):
                break
            end += 1
        while end > i + 1 and (not lines[end - 1].strip() or lines[end - 1].strip().startswith("#")):
            end -= 1
        value, comment = split_comment(match["rest"] or "")
        found[path] = (i, end, indent, key, value, comment)
        stack.append((indent, key.strip("'\"")))
    return found


def leaf(lines, entry):
    """The value text of a setting; a block list becomes a flow list. None for a section."""
    i, end, indent, _, value, _ = entry
    if value:
        return value
    items = [lines[j].strip()[1:].strip() for j in range(i + 1, end) if lines[j].strip().startswith("-")]
    if not items:
        return None if end > i + 1 else ""
    if any(":" in lines[j] and not lines[j].strip().startswith(("-", "#")) for j in range(i + 1, end)):
        return None
    quoted = [item if item[:1] in ("'", '"') else "'" + item.replace("'", "''") + "'" for item in items]
    return "[" + ", ".join(quoted) + "]"


def apply_settings(text, overrides, source):
    lines = text.splitlines()
    changed = 0
    for path, value in overrides:
        entry = entries(lines).get(path)
        if entry is None or leaf(lines, entry) is None:
            raise SystemExit(f"{source}: {path} is not a setting in this plugin version.")
        if leaf(lines, entry) == value:
            continue
        i, end, indent, key, _, comment = entry
        lines[i + 1:end] = [line for line in lines[i + 1:end] if line.strip().startswith("#")]
        lines[i] = " " * indent + key + ": " + value + comment
        changed += 1
    return "\n".join(lines) + "\n", changed


def read_overrides(path):
    overrides = []
    for number, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        key, sep, value = line.partition(": ")
        if not sep or not key.strip() or key != key.strip():
            raise SystemExit(f"{path}:{number}: expected 'dotted.key: value'.")
        overrides.append((key, value.strip()))
    return overrides


def default_config(plugins, name):
    for jar in sorted(plugins.glob("*.jar")):
        with ZipFile(jar) as archive:
            names = archive.namelist()
            descriptor = next((d for d in ("plugin.yml", "paper-plugin.yml") if d in names), None)
            if descriptor is None:
                continue
            found = re.search(r"(?m)^name:\s*['\"]?([\w.-]+)", archive.read(descriptor).decode("utf-8", "replace"))
            if found and found.group(1) == name and "config.yml" in names:
                return archive.read("config.yml").decode("utf-8")
    raise SystemExit(f"No installed {name} jar with a default config.yml in {plugins}.")


def keep(path, root, backup):
    """Moves a file or folder that is about to be replaced into the backup."""
    if backup is None or not path.exists():
        return
    target = backup / path.relative_to(root)
    target.parent.mkdir(parents=True, exist_ok=True)
    if path.is_dir():
        shutil.copytree(path, target, dirs_exist_ok=True)
    else:
        shutil.copy2(path, target)


def install_settings(runtime, backup, check):
    plugins = runtime / "plugins"
    for settings in sorted((ASSETS / "settings").glob("*.yml")):
        name = settings.stem
        config = plugins / name / "config.yml"
        text = config.read_text(encoding="utf-8") if config.is_file() else default_config(plugins, name)
        install_overrides(runtime, config, text, settings, backup, check)

    # These files belong to the game plugins. On first startup each plugin generates its installed language.
    messages = ASSETS / "messages"
    for name in ("TNTRun_reloaded", "Spleef_reloaded", "Parkour", "BlockParty"):
        source = messages / ("TNT-and-Spleef" if name in ("TNTRun_reloaded", "Spleef_reloaded") else name)
        for overrides in sorted(source.glob("*.yml")):
            target = plugins / name / overrides.name
            if target.is_file():
                install_overrides(runtime, target, target.read_text(encoding="utf-8"), overrides, backup, check)


def install_overrides(runtime, target, text, overrides, backup, check):
    updated, changed = apply_settings(text, read_overrides(overrides), overrides)
    if check or (target.is_file() and changed == 0):
        return
    keep(target, runtime, backup)
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(updated, encoding="utf-8")
    print(f"Set {changed} settings in {target.relative_to(runtime)}.")


def install_arenas(runtime, backup, check):
    for plugin in sorted(p for p in (ASSETS / "arenas").iterdir() if p.is_dir()):
        target = runtime / "plugins" / plugin.name
        for source in sorted(plugin.iterdir()):
            destination = target / source.name
            if check:
                if not (source.is_file() or source.name in WHOLE_FOLDERS):
                    raise SystemExit(f"Unexpected {source}: arena data is files, or an arenas or suelos folder.")
                continue
            if source.is_dir() and source.name in WHOLE_FOLDERS:
                if destination.is_dir() and not filecmp.dircmp(source, destination).diff_files \
                        and sorted(p.name for p in destination.iterdir()) == sorted(p.name for p in source.iterdir()):
                    continue
                keep(destination, runtime, backup)
                shutil.rmtree(destination, ignore_errors=True)
                shutil.copytree(source, destination)
            elif source.is_file():
                if destination.is_file() and filecmp.cmp(source, destination, shallow=False):
                    continue
                keep(destination, runtime, backup)
                destination.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(source, destination)
            else:
                raise SystemExit(f"Unexpected {source}: arena data is files, or an arenas or suelos folder.")
            print(f"Installed plugins/{plugin.name}/{source.name}.")


def install_maps(runtime, maps, backup, check):
    folders = sorted(p for p in maps.iterdir() if p.is_dir())
    for folder in folders:
        if not WORLD_NAME.match(folder.name) or not (folder / "level.dat").is_file() or not (folder / "region").is_dir():
            raise SystemExit(f"{folder} is not a minigame map: it needs an a-z, 0-9 and _ name, level.dat and region/.")
    if not folders:
        raise SystemExit(f"{maps} holds no minigame maps.")
    if check:
        return
    target = runtime / "world-templates/minigames"
    keep(target, runtime, backup)
    staged = target.with_name("minigames.installing")
    shutil.rmtree(staged, ignore_errors=True)
    for folder in folders:
        shutil.copytree(folder, staged / folder.name)
    shutil.rmtree(target, ignore_errors=True)
    staged.rename(target)
    print(f"Installed minigame maps: {', '.join(f.name for f in folders)}.")


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--runtime", type=Path, required=True)
    parser.add_argument("--maps", type=Path)
    parser.add_argument("--backup", type=Path)
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    if not (args.runtime / "plugins").is_dir():
        sys.exit(f"{args.runtime} is not a Paper runtime with a plugins folder.")
    install_arenas(args.runtime, args.backup, args.check)
    install_settings(args.runtime, args.backup, args.check)
    if args.maps:
        install_maps(args.runtime, args.maps, args.backup, args.check)
    if args.check:
        print("Minigame arenas, settings" + (" and maps" if args.maps else "") + " are ready to install.")


if __name__ == "__main__":
    main()
