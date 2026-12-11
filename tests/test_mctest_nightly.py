"""Exercise the school VM timer using local Git and a fake Paper user service."""
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
from zipfile import ZipFile


ROOT = Path(__file__).resolve().parents[1]
ORIGIN = "https://github.com/neilhuang007/Hill-server.git"
PUBLISHED_PLUGINS = ("BlockParty", "TNTRun_reloaded", "Spleef_reloaded", "JumpPad", "Parkour")


@unittest.skipUnless(os.name == "posix", "requires Linux flock and Bash")
class NightlyPluginUpdateTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.checkout = self.root / "hill175-staging/ms-link-source"
        self.origin = self.root / "upstream"
        self.runtime = self.root / "paper"
        self.plugin = self.runtime / "plugins/Hill175.jar"
        self.plugin.parent.mkdir(parents=True)
        self.plugin.write_text("original")
        self.config = self.runtime / "plugins/Hill175/config.yml"
        self.config.parent.mkdir()
        self.config.write_bytes(b"# operator comment\ncustom: true\n")
        self.bin = self.root / "bin"
        self.bin.mkdir()
        self.state = self.root / "state/hill175-nightly"
        self.restarts = self.root / "restarts"
        self.legacy_unit = self.root / ".config/systemd/user/hill175-minigames.service"
        self.legacy_runtime = self.root / "hill175-minigames"
        self.drop_in = self.legacy_unit.parent / "hill175-ms-link-preview.service.d/minigames.conf"
        self.retirements = self.root / "retirements"
        self.env = os.environ | {
            "HOME": str(self.root), "XDG_STATE_HOME": str(self.state.parent),
            "XDG_CONFIG_HOME": str(self.root / ".config"),
            "PATH": str(self.bin) + os.pathsep + os.environ["PATH"],
            "GIT_AUTHOR_NAME": "Test", "GIT_COMMITTER_NAME": "Test",
            "GIT_AUTHOR_EMAIL": "test@example.invalid", "GIT_COMMITTER_EMAIL": "test@example.invalid",
            "GIT_CONFIG_NOSYSTEM": "1", "GIT_CONFIG_GLOBAL": str(self.root / "gitconfig"),
            "RUNTIME": str(self.runtime), "RESTARTS": str(self.restarts),
        }
        self.git("init", "-b", "main", str(self.origin), cwd=self.root)
        (self.origin / "ops").mkdir()
        shutil.copyfile(ROOT / "ops/mctest-nightly.sh", self.origin / "ops/mctest-nightly.sh")
        shutil.copyfile(ROOT / "ops/mctest-minigames.sh", self.origin / "ops/mctest-minigames.sh")
        shutil.copyfile(ROOT / "ops/install-minigame-plugins.py", self.origin / "ops/install-minigame-plugins.py")
        (self.origin / ".gitignore").write_text("/build/\n/runtime/\n")
        assets = self.origin / "server-assets/minigames"
        assets.mkdir(parents=True)
        manifest = []
        for name in PUBLISHED_PLUGINS:
            file = assets / f"{name}.jar"
            with ZipFile(file, "w") as jar:
                jar.writestr("plugin.yml", f"name: {name}\n")
            manifest.append({"name": name, "file": file.name, "sha256": hashlib.sha256(file.read_bytes()).hexdigest()})
        (assets / "plugins.json").write_text(json.dumps(manifest))
        (self.origin / "gradlew").write_text(
            'set -eu\n[[ ! -e fail-build ]]\nmkdir -p build/libs runtime/minigame-libs\n'
            'cp source build/libs/Hill175.jar\ncp server-assets/minigames/*.jar runtime/minigame-libs/\n')
        self.publish("source", "original")
        self.git("config", "--global", f"url.{self.origin}.insteadOf", ORIGIN, cwd=self.root)
        self.git("clone", ORIGIN, str(self.checkout), cwd=self.root)
        self.command("systemctl", """case "$*" in
            "--user show hill175-minigames.service -p FragmentPath --value")
                echo "$XDG_CONFIG_HOME/systemd/user/hill175-minigames.service" ;;
            "--user show hill175-minigames.service -p WorkingDirectory --value")
                if [[ -e "$HOME/unknown-runtime" ]]; then echo "$HOME/other"; else echo "$HOME/hill175-minigames"; fi ;;
            "--user is-enabled hill175-minigames.service")
                if [[ -e "$HOME/retirements" ]]; then echo disabled; exit 1; else echo enabled; fi ;;
            "--user is-active --quiet hill175-minigames.service") [[ ! -e "$HOME/retirements" ]] ;;
            "--user disable --now hill175-minigames.service")
                cat "$RUNTIME/plugins/Hill175.jar" >> "$HOME/retirements"; echo >> "$HOME/retirements" ;;
            "--user daemon-reload") : ;;
            "--user is-active --quiet "*) [[ ! -e "$HOME/stopped" ]] ;;
            *WorkingDirectory*) echo "$RUNTIME" ;;
            *InvocationID*) echo test-invocation ;;
            "--user restart "*)
                if [[ "$(cat "$RUNTIME/plugins/Hill175.jar")" != previous ]]; then
                    for plugin in BlockParty TNTRun_reloaded Spleef_reloaded JumpPad Parkour; do
                        [[ -f "$RUNTIME/plugins/$plugin.jar" ]] || exit 91
                    done
                fi
                cat "$RUNTIME/plugins/Hill175.jar" >> "$RESTARTS"; echo >> "$RESTARTS" ;;
            *) exit 93 ;;
        esac""")
        self.command("journalctl", """[[ "$*" == *"_SYSTEMD_INVOCATION_ID=test-invocation"* ]] || exit 93
            if [[ "$(cat "$RUNTIME/plugins/Hill175.jar")" == broken ]]; then exit 1; fi
            echo '[00:00:00 INFO]: [Hill175] Hill: Minecraft Edition enabled with Microsoft school verification.'
            if [[ "$(cat "$RUNTIME/plugins/Hill175.jar")" == campus ]]; then
                echo '[00:00:01 INFO]: [Hill175] Minigame arena ready in the hub server.'
            fi
            if [[ "$(cat "$RUNTIME/plugins/Hill175.jar")" == missing-game ]]; then
                echo '[00:00:01 WARN]: [Hill175] Available minigames: [spleef]'
            fi
            echo '[00:00:01 INFO]: Done (60s)! For help, type "help"'""")
        self.command("sleep", ":")

    def command(self, name, script):
        executable = self.bin / name
        executable.write_text("#!/bin/bash\n" + script + "\n")
        executable.chmod(0o755)

    def git(self, *args, cwd=None):
        return subprocess.check_output(["git", *args], cwd=cwd or self.origin, env=self.env,
                                       stderr=subprocess.PIPE, text=True).strip()

    def publish(self, filename, value):
        (self.origin / filename).write_text(value)
        self.git("add", ".")
        self.git("commit", "-m", "Change " + filename)

    def update(self, action="--apply", success=True):
        result = subprocess.run(["bash", "ops/mctest-nightly.sh", action], env=self.env,
                                cwd=self.checkout, capture_output=True, text=True, timeout=10)
        self.assertEqual(success, result.returncode == 0, result.stdout + result.stderr)
        self.assertEqual(b"# operator comment\ncustom: true\n", self.config.read_bytes())
        return result.stdout

    def test_preview_then_deploy_once_and_pull_unrelated_changes(self):
        self.publish("source", "new")
        self.update("--check")
        self.assertFalse(self.restarts.exists())
        self.assertEqual("original", self.plugin.read_text())
        for name in PUBLISHED_PLUGINS:
            self.assertFalse((self.plugin.parent / f"{name}.jar").exists())
        self.update()
        self.update()
        self.publish("README.md", "operator notes")
        self.update()
        self.assertEqual(self.git("rev-parse", "HEAD"), self.git("rev-parse", "HEAD", cwd=self.checkout))
        self.assertEqual("new", self.plugin.read_text())
        self.assertEqual(["new"], self.restarts.read_text().splitlines())

    def test_missing_dependency_is_installed_and_loaded_with_an_unchanged_hill_jar(self):
        self.update()
        self.assertEqual(["original"], self.restarts.read_text().splitlines())
        (self.plugin.parent / "Parkour.jar").unlink()
        self.update("--check")
        self.assertFalse((self.plugin.parent / "Parkour.jar").exists())
        self.update()
        self.assertTrue((self.plugin.parent / "Parkour.jar").exists())
        self.assertEqual(["original", "original"], self.restarts.read_text().splitlines())

    def test_existing_unpinned_dependency_is_preserved_before_any_restart(self):
        self.publish("source", "new")
        custom = self.plugin.parent / "operator-parkour.jar"
        with ZipFile(custom, "w") as jar:
            jar.writestr("plugin.yml", "name: Parkour\nversion: operator\n")
        original = custom.read_bytes()
        self.update(success=False)
        self.assertEqual(original, custom.read_bytes())
        self.assertEqual("original", self.plugin.read_text())
        self.assertFalse(self.restarts.exists())

    def test_partial_minigame_startup_restores_previous_hill_jar(self):
        self.publish("source", "missing-game")
        self.update(success=False)
        self.assertEqual("original", self.plugin.read_text())
        self.assertEqual(["missing-game", "original"], self.restarts.read_text().splitlines())

    def legacy_installation(self):
        self.drop_in.parent.mkdir(parents=True)
        self.legacy_unit.write_text("[Service]\nExecStartPre=/usr/bin/python3 %h/hill175-minigames/check-access.py\n")
        self.legacy_runtime.mkdir()
        (self.legacy_runtime / "world-data").write_text("keep this world")
        self.drop_in.write_text(f"[Service]\nEnvironmentFile={self.legacy_runtime}/endpoints.env\n")

    def test_configured_backend_retires_once_after_full_deploy(self):
        self.legacy_installation()
        self.publish("source", "campus")
        self.update("--check")
        self.assertFalse(self.retirements.exists())
        self.update()
        self.update()
        self.assertEqual("campus\n", self.retirements.read_text())
        self.assertTrue(self.legacy_unit.exists())
        self.assertFalse(self.drop_in.exists())
        self.assertTrue(self.drop_in.with_suffix(".conf.retired").exists())
        self.assertEqual("keep this world", (self.legacy_runtime / "world-data").read_text())

    def test_unverified_hub_and_unknown_service_are_left_alone(self):
        self.legacy_installation()
        self.publish("source", "broken")
        self.update(success=False)
        self.assertFalse(self.retirements.exists())
        self.publish("source", "new")
        self.update()
        self.assertFalse(self.retirements.exists())
        (self.root / "unknown-runtime").touch()
        self.publish("source", "campus")
        self.update()
        self.assertFalse(self.retirements.exists())
        self.assertTrue(self.drop_in.exists())

    def test_failed_build_never_touches_live_jar_and_retries_after_pull(self):
        self.publish("source", "new")
        self.publish("fail-build", "unavailable")
        self.update(success=False)
        self.assertEqual("original", self.plugin.read_text())
        self.assertFalse(self.restarts.exists())
        self.git("rm", "fail-build")
        self.git("commit", "-m", "Repair build")
        self.update()
        self.assertEqual("new", self.plugin.read_text())

    def test_bad_start_restores_previous_jar_and_verifies_recovery(self):
        self.publish("source", "broken")
        self.update(success=False)
        self.assertEqual("original", self.plugin.read_text())
        self.assertEqual(["broken", "original"], self.restarts.read_text().splitlines())
        self.assertFalse((self.state / "pending.jar").exists())
        self.update(success=False)
        self.assertEqual(["broken", "original"], self.restarts.read_text().splitlines())
        self.publish("source", "fixed")
        self.update()
        self.assertEqual("fixed", self.plugin.read_text())

    def test_interrupted_transaction_keeps_recovery_jar_until_verified(self):
        self.state.mkdir(parents=True)
        (self.state / "pending.jar").write_text("previous")
        self.update("--check", success=False)
        self.assertFalse(self.restarts.exists())
        self.update(success=False)
        self.assertEqual("previous", self.plugin.read_text())
        self.assertFalse((self.state / "pending.jar").exists())

    def test_stopped_dirty_and_locked_checkouts_do_not_deploy(self):
        import fcntl
        self.publish("source", "new")
        (self.root / "stopped").touch()
        self.update()
        (self.root / "stopped").unlink()
        with (self.checkout.parent / "lan-update.lock").open("a") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            self.update()
        (self.checkout / "operator-note").write_text("preserve")
        self.update(success=False)
        self.assertEqual("original", (self.checkout / "source").read_text())
        self.assertFalse(self.restarts.exists())
