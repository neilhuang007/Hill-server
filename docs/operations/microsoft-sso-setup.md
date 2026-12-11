

The plugin includes a Microsoft authentication service. IT supplies the values in
[.env.example](../../.env.example); no source changes are needed. Do not treat configuration guidance as evidence that a real Hill tenant is
configured or that a pilot has been accepted.

Routine deployment runs from the school network. From a clean checkout of `main` that
matches the pushed `origin/main`, run:

```powershell
./ops/deploy-mctest.ps1
```

The script takes the shared update lock, pulls on the school VM `mctest` and runs
`ops/mctest-update.sh`. That script builds the plugin, installs the pinned Geyser and
Floodgate components, checks production settings, installs the jar, restarts Paper and
verifies the listeners and startup log. The deployment makes no nginx edits.
The one-time work below remains with IT: Entra registration and staff role assignments,
the protected environment file, DNS/TLS, and firewall rules for web and game traffic.
The VM already has the map assets.

## 1. Register the school application

In Hill's Microsoft Entra tenant, create an **App registration** named Hill: Minecraft Edition.
Select **Accounts in this organizational directory only**. Add a **Web** platform
with exactly this redirect URI, substituting the approved hostname:

```text
https://auth.example.org/auth/microsoft/callback
```

Record the **Directory (tenant) ID** and **Application (client) ID**. Under
Certificates & secrets, create a client secret and record its **value**, not its
identifier. Store it only in the protected host environment file. Set a rotation
reminder before expiry; this release uses a client secret, not certificate-based
client authentication.

In the enterprise application, set **Assignment required** to **No**. Members
and guests of Hill’s directory can sign in as players. For elevated access,
assign the corresponding staff, moderator or administrator role to the intended
accounts. The server checks these roles in the signed ID token.

[Microsoft app roles](https://learn.microsoft.com/en-us/entra/identity-platform/howto-add-app-roles-in-apps),
[user/group assignments](https://learn.microsoft.com/en-us/entra/identity/enterprise-apps/assign-user-or-group-access-portal).

The application requests `openid profile`. It uses the signed directory `name`
claim for presentation and `(tid, oid)` for the student's stable identity. Linked
game aliases share that canonical participant and school display name. IT should confirm
that the directory name is suitable for students to see and correct missing names
in Entra. No Graph directory-wide permission or email-domain test is needed.
The school account is separate from the student's Minecraft/Xbox account.
[Microsoft ID token claims](https://learn.microsoft.com/en-us/entra/identity-platform/id-token-claims-reference).

## 2. Install the environment file

On the school VM, the sign-in settings live in `~/.config/hill175/mctest.env`. The
Paper user service `hill175-ms-link-preview.service` reads that file through its
`EnvironmentFile`, so no root step is needed. The source checkout is
`~/hill175-staging/ms-link-source`. Create the file only when it does not exist yet,
then edit it in place:

```bash
mkdir -p ~/.config/hill175
install -m 0600 ~/hill175-staging/ms-link-source/.env.example ~/.config/hill175/mctest.env   # first setup only
editor ~/.config/hill175/mctest.env
```

Use `KEY=value` or `KEY='value'`, one assignment per line. Do not add `export`, shell
commands, substitutions, inline comments, escapes, or multiline values. systemd
reads the file directly and never executes it. Keep it private to `hilladmin` with
mode `0600`. The deploy checks read the unit's environment and stop the update if
Microsoft mode or any required Entra setting is missing.

| Variable | Required value / default |
| --- | --- |
| `HILL175_AUTH_MODE` | `microsoft`; `development` is only for the controlled demo |
| `HILL175_ENTRA_TENANT_ID` | Hill tenant GUID |
| `HILL175_ENTRA_CLIENT_ID` | Application/client GUID |
| `HILL175_ENTRA_CLIENT_SECRET` | Current client secret **value** |
| `HILL175_ENTRA_REQUIRED_ROLE` | Legacy student role name. Directory users receive Player access by default. |
| `HILL175_AUTH_PUBLIC_URL` | Approved HTTPS origin, e.g. `https://auth.example.org`, without a path |
| `HILL175_AUTH_PORT` | `8087`, bound to `127.0.0.1` only; allowed range 1024–65535 |
| `HILL175_MAX_LINKED_ACCOUNTS` | `4` game accounts per student; allowed range 2–20 |
| `HILL175_TRUSTED_PROXY_RANGES` | `cloudflare` by default, or a comma-separated list of trusted proxy CIDRs |
| `HILL175_BEDROCK_ENABLED` | `true` in Microsoft mode; development deployment skips Bedrock |
| `HILL175_BEDROCK_PORT` | Base port `19132`; allowed range 1024–65534. WebRTC uses the next UDP port. |

Existing environment files may still contain `HILL175_AOP_CA` and
`HILL175_REQUIRE_PROXY_CLIENT_CERT`; both are accepted but ignored.

The Java process reads environment variables at startup. Editing the file requires
a restart of the game service under the update lock; see [Connect to the VM](deployment.md#connect-to-the-vm). A `.env` file in the checkout is not automatically loaded.
Local developers can set these variables in their shell before starting Paper;
Microsoft mode still requires online-mode game authentication and the trusted
HTTPS proxy. Missing or invalid Microsoft settings stop startup; there is no
fallback to development approval.

## 3. Protect the browser endpoint

Choose the web ingress that Hill IT operates. In both cases, restrict origin TCP
443 at the firewall to the actual proxy peers and keep public origin port 80
closed. A server certificate alone does not restrict who can reach the origin.

- **Cloudflare:** Create a proxied DNS record and use **Full (strict)** with a
  matching origin certificate and key that Cloudflare trusts. Allow Cloudflare's
  published IPv4 and IPv6 ranges.
- **FortiGate or another explicit proxy:** Point public DNS at the edge and
  re-encrypt to nginx over HTTPS. Configure the edge to validate the origin
  certificate and send the public hostname as both TLS SNI and HTTP Host. Set
  `HILL175_TRUSTED_PROXY_RANGES` to the proxy's source CIDRs as nginx sees them,
  including any source NAT. Use the narrowest ranges possible (for example, a
  `/32` for each fixed IPv4 proxy address), not client networks. Do not allow
  general client traffic to originate from the same trusted addresses. Replace
  this sample `/32` with the FortiGate source address seen by nginx:

  ```dotenv
  HILL175_TRUSTED_PROXY_RANGES=192.0.2.10/32
  ```

The `cloudflare` keyword adds Cloudflare's published ranges and can be combined
with explicit CIDRs. It is the default when the range setting is left unset.
Ranges broader than IPv4 `/8` or IPv6 `/16` are rejected. The same proxy policy
applies to the optional gallery and Bedrock signaling sites, which must use
distinct hostnames covered by the origin certificate.

The certificate must be trusted by the chosen proxy; it does not have to be
Cloudflare-issued. nginx does not request or verify inbound proxy client certificates
(Authenticated Origin Pulls). On the school VM, nginx is maintained by root outside the
deployment scripts. The live site is `/etc/nginx/conf.d/hill175-mctest.conf`. It uses
the certificate at `/etc/hill175/tls/origin.pem` and routes `/` to the campus website
on 127.0.0.1:8788, `/auth/` to the sign-in service on 127.0.0.1:18087 and
`/student-map/` to Paper on 127.0.0.1:8791. The deployment does not edit nginx. The
repository file `ops/nginx/mctest-campus.conf` is a reference only and must never be
copied over the live file. Changes to nginx need someone with sudo. Bypass edge
caching and query-string logging on the entire auth hostname and do not add analytics
to the pages.

Never expose the sign-in service port publicly (18087 on the school VM). The plugin has no public endpoint that can mark a
UUID authenticated. No database or separate identity daemon is required: the
embedded service and plugin share a process, while Microsoft network calls and
link persistence run away from the game tick thread.

## 4. Build and enable Microsoft mode

The school VM accepts only Microsoft mode; the deploy check rejects a unit that does not set `HILL175_AUTH_MODE=microsoft`. Existing demo
records are not proof of school identity and are not automatically reassigned by
nickname. Preserve them for reviewed recovery; the online UUID may also differ
from a prior offline UUID. Never rename player-data files by guesswork.

```powershell
./ops/deploy-mctest.ps1
```

After the deploy, confirm the mode in the service journal on the VM:

```bash
journalctl --user -u hill175-ms-link-preview.service | grep 'enabled with Microsoft school verification'
```

The deploy script builds the plugin from the pulled source (with `-Tests` it also runs
the test suite), installs the pinned Bedrock transport, checks the authentication mode
and production settings, and verifies the Java and Bedrock listeners. The school VM's
nightly job (`hill175-nightly.timer`, 04:00 America/New_York) also rebuilds from GitHub
`main` and restarts Paper only when the verified plugin build changes. Java players need
a verified Minecraft Java account. This release targets a
direct Paper installation, not a proxy network with offline backend servers.

## 5. Bedrock transport and game ports

Microsoft deployment automatically installs the exact Geyser/Floodgate versions and
SHA-256 hashes in [the manifest](../../server-assets/bedrock-manifest.json), with
Geyser authentication set to Floodgate and Paper online mode enabled. Both plugins
run in the same server; Floodgate's separate account-linking feature is disabled
because Hill owns the school identity mapping. The installer preserves generated
keys and refuses to overwrite manually changed transport files. On the school VM the deploy script
installs the transport for UDP 19132, the port players use at `bedrock.thehill.org`. Setting enabled
to `false` skips initial installation; disabling an existing installation requires
an explicit maintenance removal/archive of its managed files.

Allow Java TCP `25565`, bound to the VM's LAN address `10.99.47.102`, and UDP `19132` for legacy RakNet
and UDP `19133` for WebRTC. Route
these directly as game traffic rather than through the HTTPS proxy. Current
Bedrock clients also need a distinct `HILL175_BEDROCK_PUBLIC_URL` for HTTPS
signaling through the trusted proxy. Keep direct public TCP access to the Bedrock
base port blocked. Keep Floodgate's private key out of Git and restrict access to
it. Hill: Minecraft Edition reads Floodgate's authenticated XUID rather than inferring Bedrock
identity from a username prefix.

Join with each edition and authenticate using the **same Hill school account**.
Both game identities then resolve to one participant with the same entries,
permissions and two-category limit. One active connection per participant is
allowed. Survival inventories remain specific to each game identity; they are
not merged across editions.

## 6. Student experience and pilot

The account key is the authenticated Java UUID or trusted Floodgate XUID, never a
mutable nickname. On both Java and Bedrock, normal Microsoft sign-in admits the
requesting connection automatically, on the first visit or a return visit. The
browser names the verified connection and asks the student to return to Minecraft.
Tell students to open only their own link and never share it. Completing Microsoft
sign-in verifies the connection that requested the link, but does not prove the
person at the browser controls that client. The challenge is single use and bound
to the requesting connection. The Microsoft callback checks the same browser
that started the exchange; account roles and local bans still apply.

In the lobby, `/verify` shows the private sign-in link. Setting a server password
is optional. Use `/verify reset` to verify in the browser and then set or replace a
password in the lobby. An existing server password still works in the native
password form or with `/login <password>` without SSO. Player sessions renew while the player stays connected and the server still allows the account.
Elevated Entra roles require fresh Microsoft verification at token expiry or after 30 minutes, whichever comes first. Local grants and bans still apply.
Password login does not recheck Hill membership or grant elevated Microsoft roles;
IT must locally ban an enrolled identity to revoke its access. These flows
describe intended operation and do not claim a real tenant pilot has passed.

Before opening admission, verify that a directory member and an invited guest can
join as players with no role assignment, and that an account outside Hill’s directory
cannot join. In both editions, check automatic admission on first and later visits,
an expired or already used link, a callback in another browser, disconnect and
rejoin during sign-in, and switching linked devices. Test existing passwords and
explicit `/verify reset` separately. Confirm both aliases see the same entries and
cannot occupy both team slots. Check name display and opening the link on actual
Bedrock devices. Repeat the camera exit and campus smoke tests.

Use the deployed Hill hostname for the live Microsoft pilot. Hill IT should review
origin access against the actual firewall and proxy configuration, including the
trusted proxy source IP allowlist. Deployment checks local configuration and
service health without probing the public edge or attempting a tenant sign-in.

## Operations and recovery

Back up the protected v2 `plugins/Hill175/school-identities.json` with competition
data and worlds. It contains student identity mappings, names and per-game salted
PBKDF2 password verifiers; restrict it and its backups.
Back up `~/.config/hill175/mctest.env` separately in protected secret storage, never Git.
Changing tenant/client values is a migration, not routine credential rotation.

An existing game account cannot silently move to another student. For an ownership
conflict, preserve the files and have an authorized operator investigate both
proofs; this release has no automated unlink/legacy-owner migration command.
Do not edit identity mappings while Paper is running. A corrupt identity store
must prevent Microsoft-mode startup.

Before the event, Hill must set its real-name disclosure policy, help contact,
event-end data/backup retention date and operator recovery procedure. Configure staff moderation in the [staff guide](staff-roles.md).
See [implementation architecture and limits](../architecture/microsoft-sso.md).
