"""Keep the dedicated Paper process closed if its admission plugin fails."""

import json
from pathlib import Path


def verify(runtime):
    path = runtime / "server.properties"
    values = dict(line.split("=", 1) for line in path.read_text().splitlines()
                  if "=" in line and not line.startswith("#"))
    for key, value in {
        "white-list": "true",
        "enforce-whitelist": "true",
        "enable-rcon": "false",
        "accepts-transfers": "true",
    }.items():
        if values.get(key) != value:
            raise ValueError(f"Minigame server requires {key}={value}")
    for filename in ("whitelist.json", "ops.json"):
        path = runtime / filename
        if path.is_symlink() or json.loads(path.read_text()) != []:
            raise ValueError(f"Minigame server requires an empty {filename}")


if __name__ == "__main__":
    verify(Path.cwd())
