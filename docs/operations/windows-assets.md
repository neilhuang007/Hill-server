# Windows map and server folder setup

Use the **asset handoff ZIP** supplied by the project owner. It contains the
campus and the exhibition hub as folders ready for the plugin, an optional Java
resource pack and checksums. Confirm the selected campus with the operator before staging it.

Every map is read from a designated folder beside `paper.jar`. Nothing in the
code names a map, a version or an archive: the folder's contents are the selection.

```text
<server>/
  paper.jar
  plugins/
    Hill175.jar
    Hill175/config.yml
  world-templates/
    hill_people_template/        campus (required)
      region/r.*.*.mca
      hill-campus-template.yml
    hill_hub/                    exhibition hub world save (required)
      level.dat
      hill-world.yml             arrival point and guide positions
      dimensions/...
    hill_auth/                   sign-in lobby world save (optional)
      level.dat
      hill-world.yml
```

## New server folder

1. Clone the GitHub repository. Create the server folder and extract the
   packet's `world-templates` folder into it. Compare file hashes with
   `SHA256SUMS` using `Get-FileHash`.
2. From the repository, in Windows PowerShell 5.1 or PowerShell 7:

   ```powershell
   .\ops\prepare-local-runtime.ps1 -Runtime D:\hill175-server
   ```

   Without `-Runtime` it prepares `runtime\server` in the checkout. It checks the
   map folders, uses an installed JDK 25 or newer (otherwise downloads the JDK
   listed in `server-assets\server-binaries.env`), builds and tests the plugin,
   downloads the listed Paper, Chunky and survival datapacks with checksum
   verification, and installs the configuration.
3. Start Paper with the command the script prints. On this first start the plugin
   imports the hub (and the lobby, if supplied) from `world-templates\`.

This helper sets up development sign-in for a demonstration. It is not a school
SSO or Windows service installer.

## Native Java 26.4

For a local Java-only server, copy the handoff's `world-templates` into a new
`runtime\server-26.4` folder, then run:

```powershell
.\ops\prepare-local-runtime.ps1 -MinecraftVersion 26.4
```

The helper installs Paper **26.4 build 60 (alpha)** and the matching Hill plugin.
Start it with the command it prints, then join `127.0.0.1:25574` with Java 26.4.
It uses fresh worlds and development sign-in. It omits the 26.2 survival datapacks,
Chunky, campus recovery dependencies and protocol translators. The optional hardened
packet recorder is 26.2-only; leave it disabled. Use the normal 26.2 profile for
school cross-play: none of the seven pinned survival packs lists 26.4, and the
[current Geyser bridge](bedrock-smoke.md) needs Java 26.3 protocol support.

## Changing a map

Stop Paper, move the old folder aside as a backup, and put the new one in its
place; do not merge two revisions. Then start Paper.

- **Campus:** new People entries and explicit owner resets copy the folder.
  Existing participant worlds keep their data and geometry. The plugin requires
  nonempty, untruncated Anvil region files and uses any supplied bounds/spawn
  metadata. An invalid template blocks new entries/resets instead of creating a
  replacement flat campus.
- **Hub and lobby:** the plugin imports a changed folder on the next start and
  keeps the world it replaces under `replaced-worlds\<name>-<UTC time>\`. An
  unchanged folder is not imported again (`plugins\Hill175\imported-worlds.yml`
  records what was imported).

A hub or lobby folder is an ordinary Minecraft Java world save with `level.dat`
directly inside. To make one from a save folder or an exported ZIP, leaving
player data behind:

```powershell
.\ops\stage-world-template.ps1 -Source "<save folder or zip>" -Destination D:\hill175-server\world-templates\hill_hub
```

The map carries its own coordinates in `hill-world.yml`, so replacing a map
needs no configuration or code change:

```yaml
spawn: [70.5, 66.1, 42.5, 0.0, 0.0]        # x, y, z and optional yaw, pitch
npcs:                                      # optional, hub only
  row: [70.5, 66.1, 44.5, 180.0, 0.0]  # center and facing of the guide row
```

For older maps without `row`, the server uses `minigames` or, if absent, `journey`.
Without a pose, guides line up four blocks in front of the arrival point.
Without the file, players arrive at the save's own spawn. An arrival point with
nothing to stand on is ignored with a warning.

No lobby map is included in the packet. Without `hill_auth\` the server keeps the
lobby it already has, or builds its own plain one. Supply only a lobby map the
school is permitted to use.

## Local join comparison

From this workstation, start the staged gameplay preview with
`./ops/start-join-preview.ps1 -Mode Development` (Java `127.0.0.1:25566`) or
`./ops/start-join-preview.ps1 -Mode Microsoft` (`127.0.0.1:25567`). Use separate
Paper saves and identity stores under `runtime/hill175-join-preview/`, staging
identical `world-templates/`, plugin, and gameplay settings in both. A login
map approved only for local inspection must not be copied to a school deployment.
Both previews require a signed-in Java client. The Microsoft console prompts for
real Entra settings privately. To preview only link generation, add `-LinkOnly`
with `-TenantId` and `-ClientId` set to the public IDs of the school app. This skips
the secret prompt and sends a private, clickable **Open Microsoft sign-in** link in
Minecraft chat on first join or `/verify`. It goes directly to Microsoft and does
not complete the exchange at Paper or admit the player. In full Microsoft mode,
`/verify` shows the school's start link. The configured HTTPS origin must route to
that same Paper instance so verification can admit the requesting connection
automatically. Only open your own private link and do not share it.

For these previews the gallery stays disabled. Put only the illustrated Java
`campus-pack.zip` in `runtime/hill175-join-preview/pack-only/` and the matching map
assets in each plugin's asset directory. From the checkout root, run the ZIP server
in its own console before launching Paper:

```powershell
& ./runtime/tools/jdk25/jdk-25.0.4.1+1/bin/jwebserver.exe -b 127.0.0.1 -p 18789 -d (Resolve-Path ./runtime/hill175-join-preview/pack-only) -o none
```

## Existing server folder

To update a server that was set up by hand: stop Paper and back up the folder,
place the map folders as above, build with JDK 25 (`.\gradlew.bat clean test jar`)
and install `build\libs\Hill-server-1.0-SNAPSHOT.jar` as `plugins\Hill175.jar`.
In `plugins\Hill175\config.yml`, preserve other settings and use:

```yaml
worlds:
  authentication-template-folder: world-templates/hill_auth
  hub-template-folder: world-templates/hill_hub
people:
  template-folder: world-templates/hill_people_template
  require-template: true
  structure-file: ""
```

Paths are relative to the server folder; absolute paths also work. Coordinates
left in an older `config.yml` (`hub-spawn`, `authentication-spawn`, `hub-npcs`
positions) are still honored when a map supplies no `hill-world.yml`.

## Resource pack

Java players can enable `resourcepacks/Hill175-campus-resources.zip` in their
client's resource packs to get the asphalt slab/stair appearance. The pack is
optional for loading the world and does not install itself. Automatic delivery
requires hosting it and configuring Paper's resource-pack URL; Bedrock needs its
own compatible pack.

This is the map and folder procedure, not complete Windows service setup.
The [SSO guide](microsoft-sso-setup.md) explains required IT values and authentication
boundaries, but its systemd/nginx automation targets Linux. Nightly updates have
not been configured for the Windows host.
