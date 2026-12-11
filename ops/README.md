# Server operations

All deployment is on `mctest`, the school's Minecraft VM. Start with the
[deployment guide](../docs/operations/deployment.md). Run from the repository root
unless instructed otherwise.

| Tool | Purpose |
| --- | --- |
| `deploy-mctest.ps1` | Deploy pushed `main` to mctest: the plugin, the [campus minigames](../docs/operations/minigame-server.md), the lobby and the Bedrock layer |
| `mctest-update.sh` | Runs on the VM under the update lock: build, check production settings, install, restart and verify |
| `mctest-nightly.sh` | The VM's nightly GitHub update of the plugin jar and campus website (`systemd/hill175-nightly.*`) |
| `mctest-minigames.sh` | Called after a deployment: once the hub reports its minigames ready, retires the old separate `hill175-minigames.service` |
| `install-bedrock.py` | Install and verify the pinned Geyser, Floodgate, ViaVersion and ViaBackwards and the Bedrock pack |
| `install-minigame-plugins.py`, `install-minigame-data.py` | Install the minigame plugins, arenas and settings into the server folder |
| `check-auth-config.py` | Validate a root-owned environment file without executing or printing credentials |
| `load-server-binaries.sh` | Read `server-assets/server-binaries.env` (Paper, Java, Chunky URLs and checksums) as data |
| `check-world-template.py` | Validate a hub or lobby map folder and its `hill-world.yml` |
| `install-survival-worldgen.sh` | Pinned datapacks, persisted seed, recoverable initial transition |
| `prepare-local-runtime.ps1` | Prepare a Windows Paper server folder (`-Runtime`), downloading Java when none is installed |
| `prepare-local-survival-worldgen.ps1` | Local worldgen staging |
| `stage-world-template.ps1` | Copy a world save or exported ZIP into a designated map folder without player data |
| `package-deployment-assets.py` | Package explicitly chosen campus, hub and optional lobby folders for IT |
| `prepare-local-campus-template.ps1` | Validate the campus already placed in the local runtime folder |
| `prepare-smoke-bot.ps1` | Stage the pinned Mineflayer compatibility fork |
| `patch-smoke-bot-protocol.mjs` | Apply the pinned protocol-data correction |
| `smoke-player.mjs` | Player regression scenarios |
| `systemd/` | `hill175-nightly`, `hill175-lan-pack` and `campus-tour` user units used on mctest, plus the unused `/opt` units |
| `nginx/` | Reference nginx sites. The live mctest site is root-managed; never copy these over it |

Not used for deployment: `deploy.ps1`, `install-server.sh`, `verify-server.sh`,
`update-server.sh`, `enable-auto-update.sh`, `backup-hill175.sh` and the
`hill175`, `hill175-update` and `hill175-backup` units. They belong to a standalone
root install under `/opt`. Do not run them against mctest.

Maps are supplied separately from Git and read from `<server>/world-templates/`;
no script names a map, version or checksum. Campus authoring tools and
internal working notes are not part of this deployment branch.
Use [the Hill IT guide](../docs/operations/microsoft-sso-setup.md) for environment
variables, tenant registration and the Java/Bedrock pilot.
