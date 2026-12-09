"""Exercise the school VM timer using local Git and a fake Paper user service."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[1]
ORIGIN = "https://github.com/neilhuang007/Hill-server.git"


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
        (self.origin / ".gitignore").write_text("/build/\n")
        (self.origin / "gradlew").write_text(
            'set -eu\n[[ ! -e fail-build ]]\nmkdir -p build/libs\ncp source build/libs/Hill175.jar\n')
        self.publish("source", "original")
        self.git("config", "--global", f"url.{self.origin}.insteadOf", ORIGIN, cwd=self.root)
        self.git("clone", ORIGIN, str(self.checkout), cwd=self.root)
        self.command("systemctl", """case "$*" in
            "--user is-active --quiet "*) [[ ! -e "$HOME/stopped" ]] ;;
            *WorkingDirectory*) echo "$RUNTIME" ;;
            *InvocationID*) echo test-invocation ;;
            "--user restart "*) cat "$RUNTIME/plugins/Hill175.jar" >> "$RESTARTS"; echo >> "$RESTARTS" ;;
            *) exit 93 ;;
        esac""")
        self.command("journalctl", """[[ "$*" == *"_SYSTEMD_INVOCATION_ID=test-invocation"* ]] || exit 93
            if [[ "$(cat "$RUNTIME/plugins/Hill175.jar")" == broken ]]; then exit 1; fi
            echo '[00:00:00 INFO]: [Hill175] Hill: Minecraft Edition enabled with Microsoft school verification.'
            echo '[00:00:01 INFO]: Done (60s)! For help, type "help"'""")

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
        self.update()
        self.update()
        self.publish("README.md", "operator notes")
        self.update()
        self.assertEqual(self.git("rev-parse", "HEAD"), self.git("rev-parse", "HEAD", cwd=self.checkout))
        self.assertEqual("new", self.plugin.read_text())
        self.assertEqual(["new"], self.restarts.read_text().splitlines())

    def test_configured_backend_updates_only_on_apply(self):
        unit = self.root / ".config/systemd/user/hill175-minigames.service"
        unit.parent.mkdir(parents=True)
        unit.touch()
        self.publish("ops/mctest-minigames.sh",
                     '[[ "$1" == nightly ]] && echo refreshed >> "$HOME/backend-updates"\n')
        self.publish("source", "new")
        update_log = self.root / "backend-updates"
        self.update("--check")
        self.assertFalse(update_log.exists())
        self.update()
        self.update()
        self.assertEqual("refreshed\n", update_log.read_text())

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
