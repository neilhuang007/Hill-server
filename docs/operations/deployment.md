# Build and deploy Hill: Minecraft Edition

All deployment is on **mctest** (Minecraft Test), the school's Minecraft VM on
The Hill School network. There is no other deployment host. The game server, the
Bedrock bridge, the Java map pack server, the campus website and the nightly
updater all run there as `hilladmin` user services. Players connect to
`java.thehill.org` (Java) and `bedrock.thehill.org`, port `19132` (Bedrock).

## Routine deployment: start here

1. Commit the reviewed changes on `main`, then check `git status --short`.
   Only committed, pushed work is deployed.
2. Push to GitHub:

   ```powershell
   git push origin main
   ```

   Others push to `main` often. If the push is refused because GitHub has newer
   commits, fetch them, rebase your commits onto them and push again.
3. From a computer on the school network, run:

   ```powershell
   ./ops/deploy-mctest.ps1
   ```

The script refuses to run unless the local checkout is exactly the pushed
`origin/main`, because the VM installs what is on GitHub, not your working tree.
It needs PuTTY `plink.exe` and `pscp.exe` on PATH and the key
`%USERPROFILE%\.ssh\hillprk.ppk`. Each deployment restarts Paper. Connected
players are disconnected and can rejoin once it is back up.

| Option | Effect |
| --- | --- |
| `-SkipLobby` | Keep the sign-in lobby already on the VM. Without it, the script uploads `runtime\lobby-red-spawn\hill_auth` (or `-Lobby DIR`). |
| `-SkipBedrockPack` | Keep the installed Bedrock campus map pack. Leave this off whenever the map form or `hill-buildings.yml` changes, so the pack is rebuilt. |
| `-BedrockOnly` | Update only Geyser, Floodgate, ViaVersion, ViaBackwards, their settings and the Bedrock pack. The Hill plugin, lobby and Paper settings stay as they are. |
| `-MinigameMaps DIR` | Also upload extra minigame maps: one folder per map, each with `level.dat` and `region/`. |
| `-Tests` | Run the Gradle tests on the VM before building the jar. |
| `-CheckOnly` | Test the connection and compare the VM checkout with GitHub. Changes nothing. |

When the lobby and Bedrock pack are already current, as for most plugin
changes, run `./ops/deploy-mctest.ps1 -SkipLobby -SkipBedrockPack`.

## What a deployment does

On your computer, `deploy-mctest.ps1` checks that the checkout matches
`origin/main` and that the VM answers on SSH. Unless skipped, it builds the
Bedrock pack from the pushed `origin/main`, using the map assets in
`runtime\hill175-bedrock-sim\plugins\Hill175\gallery-assets` (`-MapAssets`).
It uploads the lobby, pack and maps to `~/hill175-staging/deploy-<time>/` on
the VM. On the VM it takes the shared update lock, pulls `main` with `--ff-only`
into the source checkout and runs `ops/mctest-update.sh`, which:

1. builds the plugin with JDK 25;
2. prepares Geyser, Floodgate, ViaVersion and ViaBackwards and their settings
   (`ops/install-bedrock.py`);
3. checks the production settings described below and the Java map pack server.
   A wrong value stops the deployment before Paper is touched;
4. stops Paper, keeps the previous plugin jar and lobby template in
   `<server>/assets/deploy-backups/<time>/`, installs the new jar, the minigame
   plugins, arenas and settings, the lobby and the Bedrock layer, then starts
   Paper;
5. waits for Paper to finish starting, then checks the Java and Bedrock
   listeners, ViaVersion and ViaBackwards, Hill's enable line and the minigame
   arena.

The last line names the deployed commit and the backup folder.

## The server

| Item | Value |
| --- | --- |
| VM | `mctest` (Minecraft Test), `10.99.47.102` on the school network |
| Shell | `hilladmin` over SSH with PuTTY. There is no passwordless sudo. |
| Source checkout | `~/hill175-staging/ms-link-source`, tracking GitHub `main` |
| Server folder | `~/hill175-ms-link-preview`: Paper, plugins, worlds and `world-templates/` |
| Game service | `hill175-ms-link-preview.service` (systemd user unit) |
| Environment | `~/.config/hill175/mctest.env`, the unit's environment file |
| Java runtime | JDK 25 in `/opt/java25`, not on PATH; the update scripts export it |
| Paper | 26.2 build 119; URL and checksum in `server-assets/server-binaries.env` |
| Java game | TCP `25565` on `10.99.47.102` (`java.thehill.org`) |
| Bedrock | Geyser and Floodgate on UDP `19132` (`bedrock.thehill.org`) |
| Java campus map pack | `hill175-lan-pack.service`, HTTP on `10.99.47.102:18789` |
| Campus website | `campus-tour.service` on port `8788`, behind nginx |
| Update lock | `~/hill175-staging/lan-update.lock` |
| Nightly update | `hill175-nightly.timer`, 04:00 America/New_York |

nginx on the VM (`/etc/nginx/conf.d/hill175-mctest.conf`) serves HTTPS. It sends
`/` to the campus website, `/auth/` to Paper's Microsoft sign-in service on port
`18087` and `/student-map/` to Paper's map downloads on port `8791`. A bare
`/auth/` or `/student-map/` answers 404 when healthy; 502 means Paper is down or
still starting. The live site uses the certificate in `/etc/hill175/tls/`. Never
copy `ops/nginx/mctest-campus.conf` over the live file. Changing nginx or
anything under `/etc` needs someone with sudo on the VM.

## Connect to the VM

From the school network:

```powershell
plink.exe -hostkey "SHA256:kZqoupB3yuZeNK7x7T86/B5R9tIxWs3OUobFY9BLvBQ" -i "$env:USERPROFILE/.ssh/hillprk.ppk" hilladmin@10.99.47.102
```

If `plink` times out, check that the computer is on the school network before
suspecting the key. On the VM:

```bash
systemctl --user status hill175-ms-link-preview.service --no-pager
journalctl --user -u hill175-ms-link-preview.service -n 100 --no-pager
tail -n 100 ~/hill175-ms-link-preview/logs/latest.log
```

Stop or restart Paper only while holding the update lock, so a restart never
collides with a deployment or the nightly update:

```bash
flock -n ~/hill175-staging/lan-update.lock systemctl --user restart hill175-ms-link-preview.service
```

After a stop, systemd reports Java's exit status 143 as "failed"; that is normal.
Another deployer also works on this VM and takes the same lock. "Another update
holds the lock" means a deployment or the nightly update is running: wait for it.

## Settings and secrets

The sign-in settings and secrets live in `~/.config/hill175/mctest.env`. Each
deployment requires `HILL175_AUTH_MODE=microsoft`, `HILL175_ENTRA_TENANT_ID`,
`HILL175_ENTRA_CLIENT_ID`, `HILL175_ENTRA_CLIENT_SECRET` and
`HILL175_AUTH_PUBLIC_URL`. When it is missing, the deployment sets
`HILL175_CAMPUS_PACK_PUBLIC_URL=http://10.99.47.102:18789` in a drop-in for the
game service. After editing the environment file, restart the game service under
the lock. Never paste the file's contents into issues or chat. The
[Hill IT guide](microsoft-sso-setup.md) explains each variable.

Deployments keep `server.properties`, the Paper settings, plugin data and worlds.
They check, and stop on, the values that must differ from the defaults:
`server-ip=10.99.47.102`, `server-port=25565`, a blank `resource-pack` (the map
pack is offered when the map opens), `require-resource-pack` left false, and
`commands.log: false` in `spigot.yml` so `/admin` passwords never reach the log.
They also refuse a `plugins/Hill175/config.yml` that turns personal campuses
off. Plugin defaults come from the jar (`src/main/resources/config.yml`).

## Maps and world templates

Every map is read from a designated folder under
`~/hill175-ms-link-preview/world-templates/`. The code names no map, version,
archive or checksum; the folder's contents are the selection.

| Folder | Contents |
| --- | --- |
| `hill_people_template/` | Campus: `region/` and optional `hill-campus-template.yml` bounds and spawn |
| `hill_hub/` | Hub world save, `level.dat` directly inside |
| `hill_auth/` | Sign-in lobby world save, `level.dat` directly inside |
| `hill_parkour_template/` | Optional newer campus release for the Parkour and Grand Prix copies |

A hub or lobby folder is an ordinary Minecraft Java world save. Paper imports it
on its next start and records what it imported in
`plugins/Hill175/imported-worlds.yml`; unchanged folders are not imported again.
The world it replaces is kept under `replaced-worlds/<name>-<UTC time>/`. To
build a folder from a save or an exported ZIP, leaving player data behind:

```powershell
./ops/stage-world-template.ps1 -Source <save folder or zip> -Destination <folder>\hill_hub
```

The lobby goes up with every deployment that does not pass `-SkipLobby`. To
replace another map folder, copy it to the VM with `pscp.exe` (same host key and
key file as `plink`). Then, holding the update lock, stop Paper, move the old
folder aside, put the new one in place and start Paper. Never merge region files
from different revisions. Existing participant worlds keep their terrain; new
entries and owner resets use the new campus template.

A map's coordinates travel with it in an optional `hill-world.yml` beside
`level.dat`. Set `npcs.row` to the center and facing of the guide row, and leave
a flat strip with room for one empty block between guides. On older maps,
`minigames` or, failing that, `journey` supplies the center. Without a pose, the
row stands four blocks in front of the hub arrival point.

```yaml
spawn: [70.5, 66.1, 42.5, 0.0, 0.0]        # x, y, z and optional yaw, pitch
npcs:                                      # optional, hub only
  row: [70.5, 66.1, 44.5, 180.0, 0.0]
```

### Personal campus mode

`personal-campus.enabled` defaults to `true`. The first startup seeds a protected
`hill_blueprint` world and an immutable revision-0 export from the installed
People template. Each student's first sign-in copies the approved export into a
new personal world and records a separate baseline. Allow disk space for these
full copies, proposal snapshots, approved exports and recovery copies. Replacing
the template after blueprint initialization does not replace the approved
revision. See [campus parties](campus-parties.md),
[blueprint review](blueprint-review.md) and [chat safety](chat-safety.md).

## Verify the deployed service

The deployment prints its own checks. Afterwards:

1. Join with Java (`java.thehill.org`) and Bedrock (`bedrock.thehill.org`,
   port `19132`). Check sign-in, arrival in the hub and the guide row.
2. Open the hub menu and start a minigame.
3. Open `https://minecraft.thehill.org/` and check that the campus website
   answers.

The [smoke checklist](../SMOKE_TEST.md) lists the fuller set of checks. Smoke
bots (`ops/smoke-player.mjs`) create test accounts and entries, so run them
against a local server, not mctest.

## If a deployment fails

- **Before Paper stops**, for example on a checkout mismatch, an unreachable VM,
  a held lock or a `PROBLEM:` line, nothing on the server changed. Fix the cause
  and run the deployment again.
- **If Paper does not start** after the install, read
  `~/hill175-ms-link-preview/logs/latest.log`. The previous jar is in
  `<server>/assets/deploy-backups/<time>/Hill175.jar`. To put it back:

  ```bash
  cd ~/hill175-ms-link-preview
  flock -n ~/hill175-staging/lan-update.lock sh -c 'cp -p assets/deploy-backups/<time>/Hill175.jar plugins/Hill175.jar && systemctl --user restart hill175-ms-link-preview.service'
  ```

  Previous Bedrock files are under `assets/bedrock-backups/`, replaced
  minigame data under `assets/deploy-backups/<time>/minigames/` and replaced
  worlds under `replaced-worlds/`.
- Never reset the VM's source checkout, force-push `main` or copy a locally
  built jar onto the VM. Fix the source, push and deploy again.

## Backups

No system backup timer runs on mctest; the nightly update is its only timer.
Deployments keep the previous jar, lobby, Bedrock files and minigame data as
described above, and Paper keeps replaced worlds in `replaced-worlds/`. Hill's
own campus recovery and blueprint backups keep their files in `campus-backups/`
and `blueprint-backups/` in the server folder; see the
[shared campus guide](shared-campus.md) for campus recovery.

## Nightly updates

`hill175-nightly.timer` checks GitHub `main` every night at 04:00
America/New_York. It builds the plugin, installs it and restarts Paper only when
the jar changed, and rebuilds the campus website. See
[nightly GitHub updates](automatic-updates.md). To deploy `main` on demand
without the Windows script, run `systemctl --user start hill175-nightly.service`
on the VM. Unlike `deploy-mctest.ps1`, it leaves the lobby, Bedrock layer and
minigame plugins as they are.

## Build and preview locally

From the repository root with JDK 25 selected:

```powershell
.\gradlew.bat clean jar
git diff --check
git status --short
```

Linux/macOS: `bash ./gradlew clean jar`. For a local Paper server on Windows,
put the map folders in `runtime/server/world-templates/` and run
`./ops/prepare-local-runtime.ps1` (`-Runtime <folder>` prepares another folder).
It uses an installed JDK 25 or downloads the listed one, prints the command that
starts Paper and uses development authentication. Never point it at a personal
Minecraft save. With Docker running,
`uv run --python 3.13 python ops/smoke-deployment-sandbox.py` boots the built
jar in a disposable container with a synthetic campus.

## Scripts not used for deployment

`ops/deploy.ps1`, `ops/install-server.sh`, `ops/update-server.sh`,
`ops/enable-auto-update.sh`, `ops/backup-hill175.sh` and the `hill175.service`,
`hill175-update` and `hill175-backup` systemd units belong to a standalone root
install under `/opt`. They are not used for the live server. Do not run them
against mctest.
