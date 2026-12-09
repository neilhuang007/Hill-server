"""Check the dedicated backend's deployment defaults and fail closed startup guard."""

import json
from pathlib import Path
import runpy
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[1]
guard = runpy.run_path(str(ROOT / "ops/check-minigame-access.py"))["verify"]
config = runpy.run_path(str(ROOT / "ops/configure-minigames.py"))


class MinigameDeploymentTest(unittest.TestCase):
    def test_backend_ports_leave_hub_transports_available(self):
        env = config["endpoints"](Path("/admission"))
        self.assertEqual(str(Path("/admission")), env["HILL175_MINIGAMES_DIR"])
        self.assertNotEqual(env["HILL175_HUB_JAVA_PORT"], env["HILL175_MINIGAMES_JAVA_PORT"])
        hub_port = int(env["HILL175_HUB_BEDROCK_PORT"])
        game_port = int(env["HILL175_MINIGAMES_BEDROCK_PORT"])
        self.assertTrue({hub_port, hub_port + 1}.isdisjoint({game_port, game_port + 1}))
        configs = config["bedrock"].config_bytes(game_port, config["LAN"])
        geyser = configs["plugins/Geyser-Spigot/config.yml"].decode().split("\n", 1)[1]
        self.assertEqual((19134, 19135), (game_port, json.loads(geyser)["bedrock"]["webrtc-port"]))

    def test_start_requires_enforced_whitelist_and_no_privileged_entries(self):
        with tempfile.TemporaryDirectory() as folder:
            runtime = Path(folder)
            server = runtime / "server.properties"
            server.write_text("white-list=true\nenforce-whitelist=true\n"
                              "enable-rcon=false\naccepts-transfers=true\n")
            for name in ("ops.json", "whitelist.json"):
                (runtime / name).write_text("[]")
            guard(runtime)
            for name in ("ops.json", "whitelist.json"):
                with self.subTest(filename=name):
                    entries = runtime / name
                    entries.write_text('[{"name":"test"}]')
                    with self.assertRaises(ValueError):
                        guard(runtime)
                    entries.write_text("[]")
            server.write_text(server.read_text().replace("white-list=true", "white-list=false"))
            with self.assertRaises(ValueError):
                guard(runtime)

    def test_backend_properties_preserve_existing_settings(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "server.properties"
            path.write_text("# Preserve this comment\nlevel-seed=427\nonline-mode=true\n")
            config["set_values"](path, {"online-mode": "false", "white-list": "true"})
            self.assertEqual("# Preserve this comment\nlevel-seed=427\nonline-mode=false\nwhite-list=true\n",
                             path.read_text())
