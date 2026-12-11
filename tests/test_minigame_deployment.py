"""Check the manual campus minigame deployment path and compatibility flags."""

import json
from pathlib import Path
import unittest


ROOT = Path(__file__).resolve().parents[1]


class MinigameDeploymentTest(unittest.TestCase):
    def test_campus_minigames_are_enabled_with_the_hub(self):
        config = (ROOT / "src/main/resources/config.yml").read_text(encoding="utf-8")
        self.assertRegex(config, r"(?m)^minigames:\r?\n  enabled: true$")
        for name in ("configure-minigames.py", "check-minigame-access.py", "systemd/hill175-minigames.service"):
            self.assertFalse((ROOT / "ops" / name).exists())

    def test_old_flag_remains_compatible_and_bedrock_only_does_not_retire(self):
        deploy = (ROOT / "ops/deploy-mctest.ps1").read_text(encoding="utf-8")
        update = (ROOT / "ops/mctest-update.sh").read_text(encoding="utf-8")
        self.assertIn("[switch]$EnableMinigames", deploy)
        self.assertIn("--enable-minigames) shift ;;", update)
        self.assertNotIn("accepts-transfers", update)
        report_start = update.index('if [[ "${BEDROCK_ONLY}" == 1 ]]; then', update.index('step "Verify"'))
        report = update[report_start:]
        self.assertNotIn("mctest-minigames.sh retire", report[:report.index("\nelse")])
        self.assertIn("mctest-minigames.sh retire", report)

    def test_full_manual_deploy_installs_all_pinned_dependencies_before_stopping_paper(self):
        manifest = json.loads((ROOT / "server-assets/minigames/plugins.json").read_text(encoding="utf-8"))
        self.assertEqual({"BlockParty", "JumpPad", "Parkour", "Spleef_reloaded", "TNTRun_reloaded"}, {plugin["name"] for plugin in manifest})
        for plugin in manifest:
            self.assertRegex(plugin["sha256"], r"^[0-9a-f]{64}$")
            self.assertTrue(plugin["url"].startswith("https://"))
        update = (ROOT / "ops/mctest-update.sh").read_text(encoding="utf-8")
        pre_stop = update[update.index('step "Install"'):update.index('systemctl --user stop "${UNIT}"')]
        self.assertIn('if [[ "${BEDROCK_ONLY}" == 0 ]]; then\n  python3 ops/install-minigame-plugins.py '
                      '--offline --plugins "${RUNTIME}/plugins"\n  python3 ops/install-minigame-data.py --check', pre_stop)
