# Personal campus downloads

For current students and employees, `/download` offers an offline **Java Edition** copy of the signed-in player's own edited campus. Bedrock players can request the same Java ZIP and copy the private browser link from a native form. The public website is a browser tour, not a download portal. Publish school joining and personal-copy instructions only within Veracross. Do not publish shared ZIPs, temporary links, or the old gallery download form. The January alumni Google Workspace request and email delivery process requires separate school approval; do not enable it for launch.

## Player flow

1. Sign in and open **My Campus** at least once. Type `/download` from any world. Your saved personal campus must be loaded and ready; if needed, use `/party home` first. Visiting or building in someone else's world never gives you a copy of it.
2. Read the dated personal-use terms in chat (Bedrock also offers a native choice form). **Decline** consumes the prompt without making a new copy or link. **Accept** works only for the requesting player, current connection and campus, and expires after five minutes. Run `/download` again to see new choices.
3. Accepting saves the owner's campus, snapshots it into a private directory, and prepares a personalized ZIP. The link lasts 15 minutes from issuance. Refresh during preparation. Extract the `world` directory into the Java 26.2 `saves` directory. The ZIP also contains the accepted terms in `Hill Minecraft Edition Terms.txt`.
4. To capture later edits, request and accept a new copy. Working links remain valid until their own expiry. There are at most three new tickets per game UUID per hour. Failed builds have a short retry cooldown rather than consuming the successful-copy quota. A link is a bearer credential: anyone who has it can fetch that copy before expiry. Do not post it or send it to support.

The draft policy text and its version are in `DownloadTerms.java`. It permits private, noncommercial play, prohibits redistribution (including modified copies and public servers), prohibits inappropriate builds and sharing inappropriate images, and discloses copy identification and logging. Obtain Hill's approval before enabling it. Give materially changed terms a new version. Student creations such as sign text, books, item or entity names, and collaborators' builds are part of the terrain being downloaded; learners should not put personal information there.

## Deployment

Enable personal campus mode. Paper creates the expiring link, builds the ZIP and serves both the landing page and archive. In Microsoft mode it uses the existing `HILL175_AUTH_PUBLIC_URL` hostname. Leave `HILL175_STUDENT_DOWNLOAD_URL` unset. The school VM's root-managed nginx site already routes `/student-map/` to Paper, and the Paper user service reads `~/.config/hill175/mctest.env`. The default listener is `127.0.0.1:8791`. An optional `HILL175_STUDENT_DOWNLOAD_PORT` overrides the port. Leave `HILL175_GALLERY_PUBLIC_URL` unset and set `gallery.enabled` to `false` for the school VM.

For a dedicated HTTPS hostname or a development server, set `HILL175_STUDENT_DOWNLOAD_URL` to its HTTPS origin followed by `/student-map/` and install the matching proxy configuration. Remove the obsolete `HILL175_STUDENT_DOWNLOAD_EXPORT` setting before upgrading. Keep the Paper HTTP port on loopback. Its nginx site, which deployments do not edit, must proxy the bearer route to loopback with no access logs, proxy buffering or caching. Use origin TLS and restrict ingress to the trusted proxy source IPs as described in [Deployment](deployment.md#the-server). At the CDN, bypass caching, request-path logging, tracing and analytics for `/student-map/*`; purge any old static download and cached private routes. Configure game access only from ITS-approved Hill networks. For a school release, use Microsoft mode with the Hill tenant and pilot both Java and Bedrock. Development login does not verify Hill membership.

Replacing a staged template seeds **new** installations; it must not be installed over a running blueprint or a personal save. An established server needs an approved blueprint update and the normal personal-campus sync to receive the V79 garden changes. Downloads always use the player's actual saved version.

## Snapshot boundary

On Linux, the game thread verifies the owner's loaded personal world, flushes Paper, and records the file inventory and kernel change times at that point. A background worker copies those files using directory-relative, no-follow opens and checks the captured file identity, size, modification time and change time around each copy. If source data changed before or during copying, preparation fails rather than serving a mixed-version ZIP. ZIP construction uses only the resulting private directory. Use a local filesystem supporting the required Unix attributes and safe directory handles. Windows development uses a bounded synchronous copy instead. The exported overworld includes terrain, entities, POIs and selected vanilla dimension settings, with a fresh singleplayer `level.dat`; player inventories, login records, plugin files, logs and other worlds are not exported. An unsafe, missing, oversized or ambiguous world fails closed. The online snapshot limit is 256 MiB and 4,096 files with elapsed-time checks and disk headroom. Request-time saves are throttled server-wide; measure the synchronous save on a representative campus during the pilot. There are two archive builders, at most 64 active links, and no archive build backlog. Snapshot directories are removed after building; expired ZIPs are cleaned periodically, and stale snapshots/ZIPs are removed at service startup. Restart invalidates outstanding links.

## Copy identification

The ZIP comment and `world/.hill175-copy.txt` hold an opaque random copy ID and a SHA-256 digest over the snapshot file names, sizes and **pre-marker** bytes. The same ID is repeated in eligible unused chunk-sector padding across standard Anvil region files **in the exported bytes only**. Ordinary extraction preserves the padding marks even if the standalone marker file is lost. A rewrite or conversion can erase them. Visual identification uses a separate pattern of stone blocks in the exported terrain. The live personal world and the campus template retain their original blocks.

Staff can inspect an extracted region without opening Minecraft:

```text
java -cp Hill-server-1.0-SNAPSHOT.jar org.thehill.hill175.download.AnvilCopyFingerprint r.0.0.mca
```

The reader reports each supported ID found and how many slots contain it. In protected plugin data, `student-downloads/fingerprints.tsv` maps an issued fingerprint to a timestamp and game UUID. `transfers.tsv` records dated terms acceptance, issuance, preparation (snapshot digest), transfer starts and outcomes, failures and expiry. Tokens and browser identities are never logged here. `COMPLETED` means the server flushed the response, not that a particular person saved or distributed it. Correlate IDs with transfer history and independent evidence; do not attribute an incident to a person from a screenshot or a marker alone.

### Matching a screenshot

Every newly issued ticket gets a persistent copy number, including repeat requests by the same player. Refreshing a link serves its original archive. Each eligible site has 24 surveyed positions on one exposed stone surface. Six groups have four possible positions each. One block per group takes a related stone appearance, such as cracked stone bricks or polished andesite paving. Slabs keep their shape. The final group checks the other five. Original geometry, nonstone blocks and stone that the player has replaced or covered are preserved. The export skips a site if any of its 24 positions or their sight lines no longer qualify.

The V79 survey covers 3,320 candidate surfaces. A complete reference export retained 3,272 sites across 3,075 chunks. Of the 50 campus destinations with coordinates, 41 are within 32 horizontal blocks of a marked surface and 48 are within 96. An unobstructed view of a whole site distinguishes the first 1,024 issued copies. Later copies have unique combinations across the three site classes. For an ambiguous reading, add another site from the same image or another image known to show the same copy. Grass fields and open water have gaps. A player can also conceal or alter a mark.

For example, use the following commands from the checkout, setting the jar and protected state directory to the local installation. The first command lists the closest sites to the Class of 1971 Garden. The second prints a face diagram and the world coordinates of each position. On the diagram, read the altered block in each group from A through F. The third command shows the syntax for an example observation.

```sh
java -cp "$JAR" org.thehill.hill175.download.StonePhoto near 6 164
java -cp "$JAR" org.thehill.hill175.download.StonePhoto layout 910
java -cp "$JAR" org.thehill.hill175.download.StonePhoto match "$STATE" 910=313100
```

Use `?` for an unreadable group. Quote readings that contain this character in a shell. Supply further readings as additional `SITE=DIGITS` arguments. The tool requires at least one complete reading and one compatible issued copy. A site must be recorded as present in that copy. Check the reported fingerprint against the transfer record. It identifies an issued archive. Establishing who took or shared the picture requires separate evidence.

If perspective makes a face difficult to read, `ops/stone-photo-overlay.py` labels its 24 positions on a separate image. Provide four identifiable block corners on the same plane, with each corner's two world coordinates and its pixel coordinates. Use X and Z on floors, X and Y on north or south walls, and Z and Y on east or west walls. Run with `--help` for the arguments. It requires Pillow and NumPy.

Keep `stone-issues-v1.tsv` and `stone-copies-v1.tsv` private and back them up together. The first maps permanent assignment numbers to game accounts and copy IDs. The second records the exact sites present in each finished archive. Preserve the issue registry across restarts and archival so numbers cannot be reused. Keep the version 1 site catalogue with historical records. A new survey requires a new catalogue version because its row numbers identify sites.

Limit access to staff handling downloads; set an approved retention and deletion policy with Hill. Audit files fail closed at 64 MiB each; archive and rotate securely before filling them. Before release, use a pilot owner and a guest to check the exported build, verify the ZIP opens in the intended client, and confirm proxy/CDN policy and expiry through the production hostname. Portal-only issuance without a game session needs an authenticated Veracross-to-owner integration; never substitute a shared bearer, password, or a claimed player name.
