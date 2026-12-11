"""Pinned downloads, file ownership and rollback protect an existing runtime."""

import importlib.util
import io
import json
import subprocess
import sys
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
from zipfile import ZipFile


SPEC = importlib.util.spec_from_file_location(
    "bedrock_deployment", Path(__file__).resolve().parents[1] / "ops/install-bedrock.py"
)
bedrock = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(bedrock)


def jar_bytes(name):
    contents = io.BytesIO()
    with ZipFile(contents, "w") as archive:
        archive.writestr("plugin.yml", f"name: {name}\nversion: test\n")
    return contents.getvalue()


class BedrockDeploymentTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.runtime = Path(self.temporary.name)
        self.manifest = bedrock.load_manifest()
        for artifact in self.manifest["artifacts"]:
            data = jar_bytes(artifact["plugin_name"])
            artifact["sha256"] = bedrock.digest(data)
            path = bedrock.cache_path(self.runtime, artifact)
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(data)

    def installed(self):
        bedrock.prepare(self.runtime, self.manifest, 19132)
        return bedrock.install(self.runtime, self.manifest, 19132)

    def test_manifest_uses_exact_release_builds(self):
        manifest = bedrock.load_manifest()
        for artifact in manifest["artifacts"]:
            self.assertNotIn("latest", artifact["url"])
            self.assertEqual(64, len(artifact["sha256"]))
        self.assertEqual("26.2", manifest["java_minecraft"])
        self.assertEqual("26.3", manifest["bridge_java_minecraft"])
        self.assertEqual("26.40-26.70", manifest["bedrock_minecraft"])
        artifacts = {artifact["project"]: artifact for artifact in manifest["artifacts"]}
        geyser = artifacts["geyser"]
        self.assertEqual(("2.12.2", 1333), (geyser["version"], geyser["build"]))
        self.assertIn(f"https://github.com/GeyserMC/Geyser/commit/{geyser['source_commit']}", manifest["sources"])
        for project, repo, version, asset_id in (
            ("viaversion", "AshleyThew/ViaVersion-Early", "5.13.0-mc26.4-6", 858265727),
            ("viabackwards", "ViaVersion/ViaBackwards", "5.12.3", 788428616),
        ):
            with self.subTest(project=project):
                artifact = artifacts[project]
                self.assertEqual((version, asset_id), (artifact["version"], artifact["build"]))
                self.assertIn(f"https://api.github.com/repos/{repo}/releases/assets/{asset_id}", manifest["sources"])

    def test_generated_configuration_authenticates_bedrock_and_defers_linking_to_hill(self):
        data = bedrock.config_bytes(19135)
        geyser = json.loads(data["plugins/Geyser-Spigot/config.yml"].split(b"\n", 1)[1])
        floodgate = data["plugins/floodgate/config.yml"].decode()
        self.assertEqual("floodgate", geyser["java"]["auth-type"])
        self.assertEqual(19135, geyser["bedrock"]["port"])
        self.assertEqual("both", geyser["bedrock"]["transport"])
        self.assertEqual(19136, geyser["bedrock"]["webrtc-port"])
        self.assertEqual(12, geyser["config-version"])
        self.assertFalse(geyser["motd"]["passthrough-player-counts"])
        self.assertFalse(geyser["log-player-ip-addresses"])
        # The map pack is offered like the Java pack; Geyser forces packs by default.
        self.assertFalse(geyser["gameplay"]["force-resource-packs"])
        self.assertFalse(geyser["gameplay"]["enable-integrated-pack"])
        self.assertEqual(["127.0.0.1", "::1"], geyser["advanced"]["bedrock"]["signaling-trusted-proxies"])
        # Settings equal to Geyser's defaults are left out.
        self.assertNotIn("address", geyser["bedrock"])
        self.assertNotIn("signaling", geyser["bedrock"])
        self.assertNotIn("debug-mode", geyser)
        self.assertNotIn("validate-bedrock-login", geyser["advanced"]["bedrock"])
        default_port = bedrock.config_bytes(19132)["plugins/Geyser-Spigot/config.yml"].split(b"\n", 1)[1]
        self.assertNotIn("port", json.loads(default_port)["bedrock"])
        linking = floodgate.split("player-link:\n", 1)[1].split("metrics:", 1)[0]
        self.assertIn("  enabled: false\n", linking)
        self.assertIn("  enable-global-linking: false\n", linking)

    def test_school_lan_configuration_binds_and_advertises_only_the_lan_address(self):
        data = bedrock.config_bytes(19132, "10.99.47.102")
        geyser = json.loads(data["plugins/Geyser-Spigot/config.yml"].split(b"\n", 1)[1])
        self.assertEqual("10.99.47.102", geyser["bedrock"]["address"])
        self.assertEqual({"stun-discovery": False, "advertise-addresses": ["10.99.47.102"]}, geyser["bedrock"]["signaling"])
        self.assertNotIn("advanced", geyser)
        for address in ("8.8.8.8", "127.0.0.1", "0.0.0.0", "not-an-address"):
            with self.assertRaises(ValueError):
                bedrock.config_bytes(19132, address)

    def test_upgrade_from_a_packless_install_offers_the_map_pack_with_a_backup(self):
        self.installed()
        pack = self.runtime.parent / (self.runtime.name + "-pack.mcpack")
        self.addCleanup(lambda: pack.unlink(missing_ok=True))
        with ZipFile(pack, "w") as archive:
            archive.writestr("manifest.json", json.dumps({"format_version": 2, "header": {"uuid": "d758ee27-0000-4000-8000-000000000000"}}))
        previous = (self.runtime / "plugins/Geyser-Spigot/config.yml").read_bytes()
        backup = bedrock.install(self.runtime, self.manifest, 19132, "10.99.47.102", pack)
        self.assertEqual(previous, (backup / "plugins/Geyser-Spigot/config.yml").read_bytes())
        self.assertEqual(pack.read_bytes(), (self.runtime / bedrock.PACK_PATH).read_bytes())
        bedrock.verify(self.runtime, self.manifest, 19132, "10.99.47.102", pack)
        self.assertIsNone(bedrock.install(self.runtime, self.manifest, 19132, "10.99.47.102", pack))
        with ZipFile(pack, "w") as archive:
            archive.writestr("readme.txt", "not a pack")
        with self.assertRaisesRegex(ValueError, "resource pack"):
            bedrock.install(self.runtime, self.manifest, 19132, "10.99.47.102", pack)

    def test_prepare_does_not_modify_runtime_plugin_files(self):
        bedrock.prepare(self.runtime, self.manifest, 19132)
        self.assertFalse((self.runtime / "plugins").exists())
        self.assertFalse((self.runtime / bedrock.STATE).exists())

    def test_install_and_verify_are_idempotent_and_preserve_generated_keys(self):
        self.installed()
        key = self.runtime / "plugins/floodgate/key.pem"
        key.write_bytes(b"never-replace-this-generated-secret")
        paths = [self.runtime / name for name in bedrock.MANAGED_PATHS]
        before = [(path.read_bytes(), path.stat().st_mtime_ns) for path in paths]
        bedrock.verify(self.runtime, self.manifest, 19132)
        self.assertIsNone(bedrock.install(self.runtime, self.manifest, 19132))
        self.assertEqual(before, [(path.read_bytes(), path.stat().st_mtime_ns) for path in paths])
        self.assertEqual(b"never-replace-this-generated-secret", key.read_bytes())

    def test_port_change_has_recoverable_backup(self):
        self.installed()
        previous = (self.runtime / "plugins/Geyser-Spigot/config.yml").read_bytes()
        backup = bedrock.install(self.runtime, self.manifest, 19133)
        self.assertEqual(previous, (backup / "plugins/Geyser-Spigot/config.yml").read_bytes())
        bedrock.verify(self.runtime, self.manifest, 19133)
        with self.assertRaisesRegex(ValueError, "environment"):
            bedrock.verify(self.runtime, self.manifest, 19132)

    def test_upgrades_previous_manifests_without_overwriting_unmanaged_plugins(self):
        self.installed()
        state_path = self.runtime / bedrock.STATE
        for missing in (("plugins/ViaBackwards.jar",), ("plugins/ViaVersion.jar", "plugins/ViaBackwards.jar")):
            with self.subTest(missing=missing):
                state = json.loads(state_path.read_text())
                for name in missing:
                    del state["files"][name]
                state_path.write_text(json.dumps(state))
                with self.assertRaisesRegex(ValueError, "unmanaged|edited"):
                    bedrock.preflight(self.runtime, self.manifest)
                for name in missing:
                    (self.runtime / name).unlink()
                bedrock.install(self.runtime, self.manifest, 19132)
                bedrock.verify(self.runtime, self.manifest, 19132)

    def test_java_only_install_can_enable_bedrock_but_not_silently_disable_it(self):
        bridge_jars = {}
        for artifact in self.manifest["artifacts"]:
            if artifact["project"] in ("geyser", "floodgate"):
                path = bedrock.cache_path(self.runtime, artifact)
                bridge_jars[path] = path.read_bytes()
                path.unlink()
        with patch.object(bedrock, "urlopen", side_effect=AssertionError("unexpected download")):
            bedrock.prepare(self.runtime, self.manifest, None)
            bedrock.install(self.runtime, self.manifest, None)
            bedrock.verify(self.runtime, self.manifest, None)
        self.assertEqual({"ViaVersion.jar", "ViaBackwards.jar"}, {path.name for path in (self.runtime / "plugins").iterdir()})
        for path, data in bridge_jars.items():
            path.write_bytes(data)
        self.installed()
        with self.assertRaisesRegex(ValueError, "Bedrock is already installed"):
            bedrock.install(self.runtime, self.manifest, None)
        bedrock.verify(self.runtime, self.manifest, 19132)

    def test_rejects_unknown_config_before_downloading_or_writing(self):
        path = self.runtime / "plugins/Geyser-Spigot/config.yml"
        path.parent.mkdir(parents=True)
        path.write_text("manual: true\n")
        with patch.object(bedrock, "urlopen") as download:
            with self.assertRaisesRegex(ValueError, "unmanaged"):
                bedrock.prepare(self.runtime, self.manifest, 19132)
            download.assert_not_called()
        self.assertEqual("manual: true\n", path.read_text())
        self.assertFalse((self.runtime / bedrock.STATE).exists())

    def test_rejects_edited_managed_file(self):
        self.installed()
        path = self.runtime / "plugins/Geyser-Spigot/config.yml"
        path.write_text("manual: true\n")
        with self.assertRaisesRegex(ValueError, "edited"):
            bedrock.install(self.runtime, self.manifest, 19132)
        self.assertEqual("manual: true\n", path.read_text())

    def test_rejects_renamed_duplicate_plugin_by_descriptor(self):
        self.installed()
        path = self.runtime / "plugins/renamed-manual.jar"
        path.write_bytes(jar_bytes("floodgate"))
        with self.assertRaisesRegex(ValueError, "Duplicate/manual"):
            bedrock.prepare(self.runtime, self.manifest, 19132)
        self.assertTrue(path.exists())

    def test_bad_cached_hash_fails_before_any_plugin_write(self):
        artifact = self.manifest["artifacts"][0]
        bedrock.cache_path(self.runtime, artifact).write_bytes(b"corrupt")
        with self.assertRaisesRegex(ValueError, "SHA-256"):
            bedrock.install(self.runtime, self.manifest, 19132)
        self.assertFalse((self.runtime / "plugins").exists())

    def test_download_hash_failure_never_promotes_or_leaves_partial_file(self):
        artifact = self.manifest["artifacts"][0]
        path = bedrock.cache_path(self.runtime, artifact)
        path.unlink()
        response = io.BytesIO(b"bad-download")
        response.url = artifact["url"]
        with patch.object(bedrock, "urlopen", return_value=response):
            with self.assertRaisesRegex(ValueError, "SHA-256"):
                bedrock.prepare(self.runtime, self.manifest, 19132)
        self.assertFalse(path.exists())
        self.assertEqual([], list(path.parent.glob(".download-*")))

    def test_incorrect_plugin_descriptor_fails_even_with_valid_hash(self):
        artifact = self.manifest["artifacts"][0]
        path = bedrock.cache_path(self.runtime, artifact)
        contents = jar_bytes("UnrelatedPlugin")
        path.write_bytes(contents)
        artifact["sha256"] = bedrock.digest(contents)
        with self.assertRaisesRegex(ValueError, "Unexpected plugin"):
            bedrock.install(self.runtime, self.manifest, 19132)

    def test_write_failure_restores_previous_files_and_state(self):
        self.installed()
        before = {name: (self.runtime / name).read_bytes() for name in bedrock.MANAGED_PATHS}
        original = bedrock.atomic_write
        calls = 0

        def fail_second(path, contents):
            nonlocal calls
            calls += 1
            if calls == 2:
                raise OSError("simulated disk failure")
            original(path, contents)

        with patch.object(bedrock, "atomic_write", side_effect=fail_second):
            with self.assertRaisesRegex(OSError, "simulated"):
                bedrock.install(self.runtime, self.manifest, 19133)
        self.assertEqual(before, {name: (self.runtime / name).read_bytes() for name in bedrock.MANAGED_PATHS})
        bedrock.verify(self.runtime, self.manifest, 19132)

    def test_rejects_symlinked_managed_directory(self):
        outside = self.runtime / "outside"
        outside.mkdir()
        try:
            (self.runtime / "plugins").symlink_to(outside, target_is_directory=True)
        except OSError:
            self.skipTest("Creating symlinks is unavailable to this test user")
        with self.assertRaisesRegex(ValueError, "symlink"):
            bedrock.prepare(self.runtime, self.manifest, 19132)
        self.assertEqual([], list(outside.iterdir()))

    def test_rejects_invalid_port_before_writing(self):
        for port in (0, 443, 65536, True):
            with self.subTest(port=port), self.assertRaises(ValueError):
                bedrock.install(self.runtime, self.manifest, port)
        self.assertFalse((self.runtime / "plugins").exists())

    def test_refuses_mutation_when_another_process_holds_world_lock(self):
        self.installed()
        world = self.runtime / "world"
        world.mkdir()
        lock = world / "session.lock"
        lock.write_bytes(b"xxx")
        code = """
import os, sys
with open(sys.argv[1], 'r+b') as stream:
    if os.name == 'nt':
        import msvcrt
        msvcrt.locking(stream.fileno(), msvcrt.LK_NBLCK, 1)
    else:
        import fcntl
        fcntl.lockf(stream.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
    print('locked', flush=True)
    sys.stdin.readline()
"""
        process = subprocess.Popen([sys.executable, "-c", code, str(lock)], stdin=subprocess.PIPE,
                                   stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        try:
            self.assertEqual("locked\n", process.stdout.readline())
            with self.assertRaisesRegex(ValueError, "stop the service"):
                bedrock.install(self.runtime, self.manifest, 19133)
            bedrock.verify(self.runtime, self.manifest, 19132)
        finally:
            process.communicate("stop\n", timeout=10)


if __name__ == "__main__":
    unittest.main()
