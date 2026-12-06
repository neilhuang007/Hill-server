"""Reserve verified Java names before Paper switches to server password authentication on mctest."""
import argparse
import json
import os
from pathlib import Path
import re
import tempfile
from uuid import UUID


def json_file(path):
    return json.loads(path.read_bytes())


def replace_file(path, text, mode):
    with tempfile.NamedTemporaryFile("w", encoding="utf-8", dir=path.parent, delete=False) as output:
        temp = Path(output.name)
        os.fchmod(output.fileno(), mode)
        output.write(text)
        output.flush()
        os.fsync(output.fileno())
    try:
        os.replace(temp, path)
    finally:
        temp.unlink(missing_ok=True)


def setting(text, key, value):
    pattern = rf"(?m)^{re.escape(key)}=.*$"
    line = f"{key}={value}"
    if re.search(pattern, text):
        return re.sub(pattern, line, text)
    return text.rstrip() + "\n" + line + "\n"


def reserved_names(runtime, folder):
    links = json_file(folder / "school-identities.json")["gameAccounts"]
    profiles = json_file(folder / "moderation.json")["profiles"] if (folder / "moderation.json").exists() else {}
    cached = {row["uuid"]: row["name"] for row in json_file(runtime / "usercache.json")}
    reserved = {}
    for key in sorted(links):
        if not key.startswith("java:"):
            continue
        uid = key.removeprefix("java:")
        profile = profiles.get(uid, {})
        known = {name.lower() for name in (profile.get("gameName"), cached.get(uid)) if name}
        if len(known) != 1 or UUID(uid).version != 4:
            raise ValueError("Cannot identify an existing verified Java username unambiguously.")
        name = known.pop()
        if not re.fullmatch("[a-z0-9_]{1,16}", name) or name in reserved:
            raise ValueError("Invalid or overlapping verified Java username.")
        reserved[name] = uid
    return "".join(f"{name}={uid}\n" for name, uid in sorted(reserved.items()))


def configure(runtime, apply):
    folder = runtime / "plugins/Hill175"
    properties = runtime / "server.properties"
    config = folder / "config.yml"
    reservations = folder / "offline-java-profiles.properties"
    old = properties.read_text()
    body = config.read_text()
    if json_file(runtime / "ops.json"):
        raise ValueError("Remove vanilla operator grants before using the Hill password lobby.")
    if not re.search(r"(?m)^online-mode=false$", old):
        names = reserved_names(runtime, folder)
        if reservations.exists() and reservations.read_text() != names:
            raise ValueError("Existing reserved Java names differ from the verified accounts.")
    elif not reservations.is_file():
        raise ValueError("Cannot reserve historical Java names after switching to offline mode.")
    else:
        names = reservations.read_text()
    section = re.search(r"(?ms)^authentication:[ \t]*\n((?:[ \t]+[^\n]*\n|#[^\n]*\n|\n)*)", body)
    if not section:
        raise ValueError("Missing Hill authentication configuration.")
    values = section[1]
    key = "  offline-java-passwords: true\n"
    pattern = r"(?m)^  offline-java-passwords: [^\n]*\n"
    values = re.sub(pattern, key, values) if re.search(pattern, values) else key + values
    body = body[:section.start(1)] + values + body[section.end(1):]
    updated = setting(setting(old, "online-mode", "false"), "enforce-secure-profile", "false")
    if apply:
        if not reservations.exists():
            replace_file(reservations, names, 0o600)
        if config.read_text() != body:
            replace_file(config, body, config.stat().st_mode & 0o777)
        if updated != old:
            replace_file(properties, updated, properties.stat().st_mode & 0o777)
    print(f"Java username reservations: {len(names.splitlines())}. Hill verification and individual passwords required.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("runtime", type=Path)
    parser.add_argument("--apply", action="store_true")
    args = parser.parse_args()
    configure(args.runtime, args.apply)
