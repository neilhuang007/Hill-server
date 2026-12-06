

The plugin includes a Microsoft authentication service. IT supplies the values in
[.env.example](../../.env.example); no source changes are needed. Do not treat configuration guidance as evidence that a real Hill tenant is
configured or that a pilot has been accepted.

Routine deployment is one local command from a clean, committed `main` checkout:

```powershell
./ops/deploy.ps1 -Mode Microsoft
```

The command pushes to GitHub, pulls that exact revision through PuTTY, then builds,
tests, takes a cold backup, installs Java/Bedrock components, configures nginx and
verifies startup. No plugin downloads or nginx edits are needed by the operator.
The one-time work below remains with IT: Entra registration and staff role assignments,
the protected environment file, DNS/TLS, and firewall rules for web and game traffic.
The existing host already has the map assets and Borg backup repository; a new host
also needs the [initial host and asset setup](deployment.md).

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

After pushing locally and pulling the source in `/opt/Hill-server`, use a root shell
on the server. The [deployment guide](deployment.md) describes PuTTY access, assets,
backup and source builds.

```bash
install -d -m 0700 -o root -g root /etc/hill175
install -m 0600 -o root -g root /opt/Hill-server/.env.example /etc/hill175/hill175.env
editor /etc/hill175/hill175.env
python3 /opt/Hill-server/ops/check-auth-config.py --expect-mode microsoft
```

Run the copy command only when first creating the file; upgrades preserve it.
Use `KEY=value` or `KEY='value'`, one assignment per line. Do not add `export`, shell
commands, substitutions, inline comments, escapes, or multiline values. systemd
reads the file directly; the installer never executes it. Keep it root-owned with
mode `0600`; systemd passes the variables to the `hill175` service account.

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
| `HILL175_ORIGIN_CERT` | nginx HTTPS server certificate, `/etc/hill175/tls/origin.pem` |
| `HILL175_ORIGIN_KEY` | `/etc/hill175/tls/origin.key`, root-owned mode `0600` |
| `HILL175_TRUSTED_PROXY_RANGES` | `cloudflare` by default, or a comma-separated list of trusted proxy CIDRs |
| `HILL175_BEDROCK_ENABLED` | `true` in Microsoft mode; development deployment skips Bedrock |
| `HILL175_BEDROCK_PORT` | Base port `19132`; allowed range 1024–65534. WebRTC uses the next UDP port. |

Existing environment files may still contain `HILL175_AOP_CA` and
`HILL175_REQUIRE_PROXY_CLIENT_CERT`; both are accepted but ignored.

The Java process reads environment variables at startup. Editing the file requires
a service restart. A `.env` file in the checkout is not automatically loaded.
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

Install `nginx` and `openssl` and place the HTTPS server certificate and private
key at the configured paths. The certificate must be trusted by the chosen proxy;
it does not have to be Cloudflare-issued. nginx does not request or verify inbound
proxy client certificates (Authenticated Origin Pulls).
Before stopping Paper, the installer checks the certificate hostname, expiry and
key match. It generates `/etc/nginx/conf.d/hill175-auth.conf` with canonical Host
and SNI checks, the proxy peer allowlist and a loopback upstream, then tests and
reloads nginx during deployment. A failed site update restores the previous
managed configuration. Existing manual files at that path are preserved and must
be reviewed before adoption. Bypass edge caching and query-string logging on the
entire auth hostname and do not add analytics to the pages.

Never expose port 8087 publicly. The plugin has no public endpoint that can mark a
UUID authenticated. No database or separate identity daemon is required: the
embedded service and plugin share a process, while Microsoft network calls and
link persistence run away from the game tick thread.

## 4. Build and enable Microsoft mode

The installer backs up the demo runtime before switching authentication modes. Existing demo
records are not proof of school identity and are not automatically reassigned by
nickname. Preserve them for reviewed recovery; the online UUID may also differ
from a prior offline UUID. Never rename player-data files by guesswork.

```bash
cd /opt/Hill-server
bash ops/install-server.sh --microsoft
bash ops/verify-server.sh
```

The installer builds and tests from the pulled source, preserves the environment
file, sets `online-mode=true`, installs the pinned Bedrock transport and nginx site,
then checks the authentication mode and listeners. Java players need a verified
Minecraft Java account. This release targets a
direct Paper installation, not a proxy network with offline backend servers.

For the controlled demo, use `HILL175_AUTH_MODE=development` and
`bash ops/install-server.sh --allow-development-auth`. A mismatch between the flag
and the existing environment file is rejected before the server is stopped.

## 5. Bedrock transport and game ports

Microsoft deployment automatically installs the exact Geyser/Floodgate versions and
SHA-256 hashes in [the manifest](../../server-assets/bedrock-manifest.json), with
Geyser authentication set to Floodgate and Paper online mode enabled. Both plugins
run in the same server; Floodgate's separate account-linking feature is disabled
because Hill owns the school identity mapping. The installer preserves generated
keys and refuses to overwrite manually changed transport files. Set the UDP port
in the environment file rather than editing plugin configuration. Setting enabled
to `false` skips initial installation; disabling an existing installation requires
an explicit maintenance removal/archive of its managed files.

Allow Java TCP `25566` and, when Bedrock is enabled, UDP `19132` for legacy RakNet
and UDP `19133` for WebRTC (or the configured base port and the next port). Route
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
Back up `/etc/hill175/hill175.env` separately in protected secret storage, never Git.
Changing tenant/client values is a migration, not routine credential rotation.

An existing game account cannot silently move to another student. For an ownership
conflict, preserve the files and have an authorized operator investigate both
proofs; this release has no automated unlink/legacy-owner migration command.
Do not edit identity mappings while Paper is running. A corrupt identity store
must prevent Microsoft-mode startup.

Before the event, Hill must set its real-name disclosure policy, help contact,
event-end data/backup retention date and operator recovery procedure. Configure staff moderation in the [staff guide](staff-roles.md).
See [implementation architecture and limits](../architecture/microsoft-sso.md).
