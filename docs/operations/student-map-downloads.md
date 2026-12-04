# Personal campus downloads

For current students and employees, `/download` offers an offline **Java Edition** copy of the signed-in player's own edited campus. Bedrock players can request the same Java ZIP; it is not a Bedrock `.mcworld`. The public website is a browser tour, not a download portal. Publish school joining and personal-copy instructions only within Veracross. Do not publish shared ZIPs, temporary links, or the old gallery download form. The January alumni Google Workspace request and email delivery process requires separate school approval; do not enable it for launch.

## Player flow

1. Sign in and open **My Campus** at least once. Type `/download` from any world. Your saved personal campus must be loaded and ready; if needed, use `/party home` first. Visiting or building in someone else's world never gives you a copy of it.
2. Read the dated personal-use terms in chat (Bedrock also offers a native choice form). **Decline** consumes the prompt without making a new copy or link. **Accept** works only for the requesting player, current connection and campus, and expires after five minutes. Run `/download` again to see new choices.
3. Accepting saves the owner's campus, snapshots it into a private directory, and prepares a personalized ZIP. The link lasts 15 minutes from issuance. Refresh during preparation. Extract the `world` directory into the Java 26.2 `saves` directory. The ZIP also contains the accepted terms in `Hill-175-terms.txt`.
4. To capture later edits, request and accept a new copy. Working links remain valid until their own expiry. There are at most three new tickets per game UUID per hour. Failed builds have a short retry cooldown rather than consuming the successful-copy quota. A link is a bearer credential: anyone who has it can fetch that copy before expiry. Do not post it or send it to support.

The draft policy text and its version are in `DownloadTerms.java`. It permits private, noncommercial play, prohibits redistribution (including modified copies and public servers), prohibits inappropriate builds and sharing inappropriate images, and discloses copy identification and logging. Obtain Hill's approval before enabling it. Give materially changed terms a new version. Student creations such as sign text, books, item or entity names, and collaborators' builds are part of the terrain being downloaded; learners should not put personal information there.

## Deployment

Enable personal campus mode. Configure the download URL in the environment loaded by the Paper service and use the same values for the nginx installer. The packaged service reads `/etc/hill175/hill175.env`. Replace the example hostname with the school's actual download hostname. Leave `HILL175_GALLERY_PUBLIC_URL` unset and set `gallery.enabled` to `false` for the school VM.

```text
HILL175_STUDENT_DOWNLOAD_URL=https://downloads.example.org/student-map/
HILL175_STUDENT_DOWNLOAD_PORT=8791
```

The port defaults to `8791`. Setting the URL enables this HTTPS route. **Remove `HILL175_STUDENT_DOWNLOAD_EXPORT` from old deployments**. It is rejected, not used as a fallback. Do not expose the port directly. Deployment configures nginx to proxy the bearer route to loopback with no access logs, proxy buffering or caching. Use origin TLS and restrict ingress to the trusted proxy source IPs as described in [Deployment](deployment.md#network-and-microsoft-sso). At the CDN, bypass caching, request-path logging, tracing and analytics for `/student-map/*`; purge any old static download and cached private routes. Configure game access only from ITS-approved Hill networks. For a school release, use Microsoft mode with the Hill tenant and pilot both Java and Bedrock. Development login does not verify Hill membership.

Replacing a staged template seeds **new** installations; it must not be installed over a running blueprint or a personal save. An established server needs an approved blueprint update and the normal personal-campus sync to receive the V79 garden changes. Downloads always use the player's actual saved version.

## Snapshot boundary

On Linux, the game thread verifies the owner's loaded personal world, flushes Paper, and records the file inventory and kernel change times at that point. A background worker copies those files using directory-relative, no-follow opens and checks the captured file identity, size, modification time and change time around each copy. If source data changed before or during copying, preparation fails rather than serving a mixed-version ZIP. ZIP construction uses only the resulting private directory. Use a local filesystem supporting the required Unix attributes and safe directory handles. Windows development uses a bounded synchronous copy instead. The exported overworld includes terrain, entities, POIs and selected vanilla dimension settings, with a fresh singleplayer `level.dat`; player inventories, login records, plugin files, logs and other worlds are not exported. An unsafe, missing, oversized or ambiguous world fails closed. The online snapshot limit is 256 MiB and 4,096 files with elapsed-time checks and disk headroom. Request-time saves are throttled server-wide; measure the synchronous save on a representative campus during the pilot. There are two archive builders, at most 64 active links, and no archive build backlog. Snapshot directories are removed after building; expired ZIPs are cleaned periodically, and stale snapshots/ZIPs are removed at service startup. Restart invalidates outstanding links.

## Copy identification

The ZIP comment and `world/.hill175-copy.txt` hold an opaque random copy ID and a SHA-256 digest over the snapshot file names, sizes and **pre-marker** bytes. The same ID is repeated in eligible unused chunk-sector padding across standard Anvil region files **in the exported bytes only**. No block, texture, chunk payload, or live save is changed. Ordinary extraction preserves these marks even if the standalone marker file is lost. A rewrite, conversion or deliberate removal can erase them, and marks can be transplanted. Grass blocks have no writable rotation, and identical rendered pixels cannot reveal which file produced a screenshot.

Staff can inspect an extracted region without opening Minecraft:

```text
java -cp Hill-server-1.0-SNAPSHOT.jar org.thehill.hill175.download.AnvilCopyFingerprint r.0.0.mca
```

The reader reports each supported ID found and how many slots contain it. In protected plugin data, `student-downloads/fingerprints.tsv` maps an issued fingerprint to a timestamp and game UUID. `transfers.tsv` records dated terms acceptance, issuance, preparation (snapshot digest), transfer starts and outcomes, failures and expiry. Tokens and browser identities are never logged here. `COMPLETED` means the server flushed the response, not that a particular person saved or distributed it. Correlate IDs with transfer history and independent evidence; do not attribute an incident to a person from a screenshot or a marker alone.

Limit access to staff handling downloads; set an approved retention and deletion policy with Hill. Audit files fail closed at 64 MiB each; archive and rotate securely before filling them. Before release, use a pilot owner and a guest to check the exported build, verify the ZIP opens in the intended client, and confirm proxy/CDN policy and expiry through the production hostname. Portal-only issuance without a game session needs an authenticated Veracross-to-owner integration; never substitute a shared bearer, password, or a claimed player name.
