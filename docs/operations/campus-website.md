# Campus website

The public site is a join page and a view-only browser tour. The homepage is a plain page in the same theme as the sign in and download pages: a **Join the server** heading, buttons to the Minecraft page on the Veracross [student portal](https://portals.veracross.com/thehill/student/pages/Minecraft) and [employee portal](https://portals.veracross.com/thehill/faculty/pages/Minecraft). Those pages hold the join instructions and require a school sign in. Directly below the portal buttons, a **Fly through campus** banner with a campus render and a green button opens the tour. Below it, **Don’t have Minecraft?** shows a single Hill launcher download that preselects Windows or Mac when recognized. Players can change the platform or select it manually on other devices. Downloading opens the matching setup guide in a new window. The official Java and Bedrock store links remain below. The tour needs WebGL and JavaScript, not a school account or a Minecraft installation. The public site does not publish a server address, a shared-password world download, alumni forms, or a gallery index. The school can separately publish the [private Veracross copy](../../ops/handoff/veracross-minecraft-copy.txt).

The website uses the explicitly selected V79 reconstruction draft in `server-assets/campus-website-source.json`, independent of the server's template and existing player saves. The view does not grant game access. A player's own campus is downloaded through the authenticated in-game `/download` workflow, never from the public homepage.

## Prepare and preview

Use the sibling `Hill-campus-work` workspace, the prepared Stoneborn/Minecraft browser assets in `runtime/gallery-assets`, selected title artwork in `runtime/title-blockbench`, BlueMap 5.23 CLI in `runtime/tools/bluemap`, and JDK 25. Run from the checkout root:

Stage the two username-entry ZIPs from the local Hill client build before starting the preview or packaging a release. The files without `-Players-` are fixed-user builds and are not published.

```powershell
New-Item -ItemType Directory -Force runtime/gallery-assets/launchers | Out-Null
Copy-Item build/hill-client/HillMinecraft-Players-Windows.zip, build/hill-client/HillMinecraft-Players-macOS.zip runtime/gallery-assets/launchers/
uv run --python 3.13 --with nbtlib python ops/prepare-campus-site.py --output runtime/campus-site-v79 --render
./ops/campus-site.ps1 -Action Start -Port 8792
./ops/campus-site.ps1 -Action Status
./ops/campus-site.ps1 -Action Stop
```

V79 is the preview launcher's default. `-Site` can name a different prepared output. Preparation copies only terrain and level settings to a private local render snapshot, removes the saved player record, and supplies the selected asphalt resource pack to BlueMap. It never edits the authoring world or a player's save. `campus.json` marks the tour ready only after the rendered meshes and opening-view inventory are available. The previous V76 output is untouched. Use a separate output folder when replacing the selected revision.

## Deploy the generated assets

After rendering, create the deployment archive. This is an **operator-only transfer**, not a web download:

```powershell
uv run --python 3.13 python ops/prepare-campus-site.py --output runtime/campus-site-v79 --deployment-archive runtime/Hill175-public-campus-v79.zip
```

The archive contains the rendered mesh tiles, browser artwork, both player ZIPs under `launchers/`, and `SHA256SUMS`. It excludes the Minecraft world, credentials, the render snapshot, source paths, exposed live player data, and old download files. On the school VM, extract into a new staging folder, run `sha256sum --check --quiet SHA256SUMS` there, and move the complete `campus-site` subfolder into the plugin's configured `campus-site.asset-directory` (on mctest, `~/hill175-ms-link-preview/plugins/Hill175/gallery-assets/`). Move the previous `campus-site` aside, then place the new folder; do not merge revisions. Install the `launchers/` folder and flagged browser artwork files from the archive root into `campus-site.asset-directory` as well, preserving other assets already used by the game. Keep the installed files readable by `hilladmin`, which runs the Paper user service. Do not copy the render workspace itself. Deploy application code through `ops/deploy-mctest.ps1` (see [Microsoft sign-in setup](microsoft-sso-setup.md)), not by copying edited source.

The Hill School's website can link **Explore The Hill School in Minecraft** to the approved public tour host's `/visit/` or link to its campus homepage. A cross-origin iframe embed is not supported: the tour shell forbids framing, and the inner `/map/` viewer allows same-origin framing only. Use a regular CMS link on `thehill.org`; publishing on the school's host or choosing and provisioning a branded tour hostname, DNS, Cloudflare/HTTPS and origin access is IT work. Do not loosen frame policy to make an embed work. Use the existing public campus host nginx HTTPS setup and restrict origin ingress to the trusted proxy source IPs as described in [Deployment](deployment.md#the-server); keep the application listener on loopback. IT should confirm public-use approval for the school branding and bundled artwork (including the [Stoneborn assets](campus-website-artwork.md)), verify the real HTTPS URL opens the rendered tour while unauthenticated, and bypass Cloudflare caching on capability and `/student-map/` responses.

## School VM

On the school network, open [the campus homepage](https://minecraft.thehill.org/). The VM runs the tour as the user service `campus-tour.service` on `127.0.0.1:8788`. nginx routes `/auth/` to Microsoft sign in and `/student-map/` to personal downloads.

To add the player downloads to an existing tour release, copy the two staged player ZIPs into `~/campus-tour/current/runtime/gallery-assets/launchers/`. The nightly job updates the site code, not these binary assets.

For a new release of the rendered assets, extract the website archive into `runtime/gallery-assets` inside a fresh release directory and verify its `SHA256SUMS`. From the pulled checkout, run `JAVA_HOME=/opt/java25 bash ops/build-campus-tour.sh /path/to/release/site.jar`. Point `~/campus-tour/current` at the verified release and restart the tour user service. After that, the [nightly update](automatic-updates.md) rebuilds `site.jar` from GitHub `main` and restarts only the tour when the pages or site code change, so homepage edits go live by the next morning without a manual deploy. The tour unit is in `ops/systemd/campus-tour.service`. The live nginx site is `/etc/nginx/conf.d/hill175-mctest.conf`, maintained by root. The repository file `ops/nginx/mctest-campus.conf` is a reference copy and must never be copied over the live file.

## Activity dashboard

On the school network, staff open the dashboard at **`https://minecraft.thehill.org/admin/password`**. `password` is a literal part of the path, not the credential. nginx asks for a dashboard login with HTTPS Basic authentication. `/admin`, `/admin/`, `/activity/` and `/api/activity` return 404. The dashboard shows 7- and 30-day totals, trends and a daily table, styled with the bundled Minecraft fonts and the [Mojang web theme](https://github.com/Mojang/web-theme-bootstrap). It contacts no outside site.

- **Server joins** counts Paper player join events, including reconnects before school sign in. **First joins** is the subset where Paper reports that the account has never played on this server. **Total players over time** adds up those first joins. It counts first-time game accounts, not distinct students or successful sign-ins.
- **Homepage views** and **tour views** count successful `GET /` and `GET /visit/` page responses, including reloads and bots. Asset loads, `HEAD`, health checks, dashboard views, sign-in pages and downloads are not counted.
- Counting starts when the updated software runs. Each source keeps 90 UTC days, saves about once a minute and on clean shutdown. A day with no observations from a source shows as missing, not zero. No IP addresses, names, account identifiers or cookies are stored.

Paper writes `plugins/Hill175/activity/game.tsv` in its runtime. The tour keeps its own counts in `~/.local/state/hill175-activity/web.tsv` and serves the dashboard on `127.0.0.1:8793`. `ops/systemd/campus-tour.service` passes both paths and sets `HILL175_ACTIVITY_ADMIN_ENABLED=true`; without both, the dashboard listener stays off. A local preview never opens it. After installing a changed unit, run `systemctl --user daemon-reload` and restart the tour.

To publish the dashboard through nginx, or to add or change a staff login, run this on the VM as an operator. It asks for the sudo password and then the new dashboard password:

```sh
sudo bash ~/hill175-staging/ms-link-source/ops/install-activity-admin.sh staff-name
```

The script adds the rate-limit zone (`ops/nginx/hill175-activity-zone.conf`) and the dashboard locations (`ops/nginx/hill175-activity-admin.conf`) to the existing site, writes the login to `/etc/nginx/hill175-activity.htpasswd`, and reloads nginx. If `nginx -t` fails, it restores the previous files. Use a separate dashboard password, not a game administrator password, and never put it in a URL or in Git.

## Browser routes and boundaries

- `/#player-faq` opens the player Q&A directly below **Don’t have Minecraft?** on the homepage. It leads with activities and minigames, then covers downloads, friend invites, cross-play and build approval. The old `/player-faq.html` URL redirects here.
- `/` shows how to join; `/theme/` serves the shared sign in theme (stylesheets and Minecraft fonts from `auth/assets`); `/visit/` contains the interactive tour; `/map/` serves the static BlueMap viewer. Same-origin `/map/` gets the viewer's scoped browser-policy exceptions. No real player or marker files are served; the viewer's poll endpoints return empty placeholders.
- Legacy browser download/welcome/join paths are not served, even if the previous runtime files remain on disk. The personal `/student-map/` handler, when configured, is a separate ticket service with no link from the public tour. It is not a static web asset.
- Rendered assets support browser caching and ETag revalidation. The tour reveals the 3D view after its opening meshes have loaded. Essential map controls, loading/retry feedback, and the link back to campus home remain available.
