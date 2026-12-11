# Microsoft school verification and linked game accounts

The source implements single-tenant Microsoft OIDC, automatic game admission
after browser verification, durable identity linking and participant-based
competition ownership, with optional native password admission for linked game
identities. Configuration is entirely through
environment variables; see the [Hill IT setup guide](../operations/microsoft-sso-setup.md).
Do not infer real Hill tenant or pilot acceptance from implementation.

## Identity model

| Concept | Authority |
| --- | --- |
| School participant | Immutable Entra `(tid, oid)`, stored as `entra:<tenant>:<object>` |
| School eligibility | A verified user identity in the configured Hill tenant, including invited guests |
| Java account | UUID authenticated by an online-mode Paper server |
| Bedrock account | XUID returned by the trusted Floodgate API |
| Game identity | Authenticated Java UUID or trusted Floodgate XUID; never a mutable nickname |
| Account link | First login binds the game identity to one school participant; multiple identities may link to that participant |
| Display name | Plain, sanitized signed directory `name` from the validated Microsoft ID token; aliases share the canonical participant |
| Competition ownership | Participant key, shared across all linked game identities |
| Survival state | Game UUID; inventories are not merged between editions |

Email addresses, Minecraft names and display names never establish school
eligibility or account ownership. Members and guests of Hill’s directory receive Player access by default. Staff roles and participant based moderation are
described in the [staff guide](../operations/staff-roles.md).
A recreated directory object has a new identity and needs
operator-reviewed recovery. [Microsoft claims reference](https://learn.microsoft.com/en-us/entra/identity-platform/id-token-claims-reference).

## Flow and trust boundaries

```mermaid
sequenceDiagram
    participant Game as Java / Bedrock client
    participant Paper as Hill: Minecraft Edition plugin (server thread)
    participant Worker as Hill: Minecraft Edition sign-in worker
    participant Web as Embedded auth service
    participant Browser as Browser through Cloudflare / nginx
    participant Entra as Hill Microsoft Entra
    Game->>Paper: Join with verified game identity
    Paper->>Web: Create challenge for fresh connection nonce
    Paper-->>Game: HTTPS sign-in link; remain in lobby
    Browser->>Web: Open challenge URL
    Web-->>Browser: Tenant authorization URL, state, nonce, PKCE
    Browser->>Entra: Sign in to school account
    Entra-->>Browser: Redirect with authorization code
    Browser->>Web: Callback with browser cookie and state
    Web->>Entra: Redeem code with client credential and PKCE
    Web->>Web: Validate Hill directory identity and read optional staff roles
    Web->>Web: Publish in-memory readiness for requesting connection
    Web-->>Browser: School sign-in verified; return to Minecraft
    Paper->>Web: Poll readiness by connection ID (in process)
    Web-->>Paper: Ready
    Paper->>Worker: Finish verification for that connection
    Worker->>Web: Consume challenge and check eligibility (in process)
    Web->>Web: Atomically persist participant and game link
    Web-->>Worker: Verified session result
    Worker-->>Paper: Schedule result on server thread
    Paper->>Paper: Recheck live connection and result; enforce one active alias
    Paper-->>Game: Release lobby and apply participant ownership
```

Only open your own link and keep it private. Whoever completes Microsoft sign-in
through the link verifies the game connection that requested it. The link binds
the result to that connection, but does not prove that the person in the browser
controls the Minecraft client. State, a secure browser cookie, nonce and PKCE
bind the Microsoft exchange to the same browser that started it and to the
original request. Disconnect, expiry, replacement or restart invalidates pending
challenges. The callback reports school verification only. The game checks and
persists the link separately before admitting the player. The verified session
result stays in process and is not available through an HTTP endpoint. The
configured callback is fixed, and Microsoft endpoints are derived from the
configured tenant, never browser input.
[Authorization code flow](https://learn.microsoft.com/en-us/entra/identity-platform/v2-oauth2-auth-code-flow).

The service exchanges the authorization code over bounded HTTPS requests and uses
Nimbus OIDC for cryptographic ID-token verification. Application checks require
RS256, Microsoft signing keys, the exact
issuer and audience, current token lifetime, nonce, tenant, object ID and a usable school name. Signed staff roles grant the corresponding server permissions. Tokens and client credentials are never sent to the Minecraft
client or persisted in the identity store. The flow requests `openid profile`,
without `offline_access` or a Graph directory permission.
[Nimbus OIDC validation](https://connect2id.com/blog/how-to-validate-an-openid-connect-id-token).

Challenges last five minutes, are bounded in memory and can be used only once.
On both Java and Bedrock, normal Microsoft sign-in admits first-time and returning
players automatically. No server password is required. Use `/verify` in the
lobby to open the sign-in link, or `/verify reset` to start explicit server
password setup or replacement after Hill verification. An existing server
password still works in the native password form or with `/login <password>`
without SSO.

Microsoft admission uses the validated Entra role under the existing live
session and role policy. Microsoft may reuse its own browser session under
Hill's Conditional Access policy. Local grants and bans continue to apply.
Password admission neither rechecks Hill membership nor grants elevated
Microsoft roles; IT must locally ban an enrolled account to revoke its access.

## Implementation boundaries

- `auth.sso`: strict environment configuration, Microsoft client/validator,
  challenge and HTTP service, and atomic private identity storage. No Bukkit
  dependency and no public grant/UUID approval endpoint.
- `auth.SsoPlayerSessions`: trusted game identity, per-connection nonce, asynchronous
  verification result, main-thread admission, one active connection per participant,
  session expiry and visibility/name presentation.
- `CompetitionModule`: resolves the authenticated participant before membership,
  entry limits, invitations, edits and building permission checks. Commands and
  menus use this same participant key.
- First-login linking, registration and password login use the authenticated
  Java UUID or Floodgate XUID, not a nickname. The protected v2 identity file
  stores per-game salted PBKDF2 password verifiers. No additional service or
  configuration is introduced.

The earlier proposal used a separate identity service and SQL database. For this
single-server deployment the implementation uses an embedded HTTP service on
`127.0.0.1`, bounded worker pools, and one atomically replaced identity file. This
keeps the deployment to one service and avoids an internal network grant protocol.
The v2 identity file is process-locked; participant and game-link changes persist
together before admission, and password verifiers use per-game salted PBKDF2. Competing claims cannot reassign a game identity. This storage
design is for one Paper instance, not multiple writers or a server network.

Existing competition entries keep their IDs and world paths. SSO entries store
participant keys in the existing membership field. Old development nickname
records remain unverified and receive no automatic ownership transfer. Canonical
identity means a student's aliases cannot consume extra category slots or occupy
both places on a team. One participant can have only one active connection.

## Presentation and privacy

Chat, player list and competition menus use the school display name. Verified viewers see the school name on a text display above each visible player.
Their scoreboard hides the native Minecraft name tag. School mode
suppresses public player samples, join/quit, death and advancement broadcasts.
The Hill command allowlist also applies in survival, preventing vanilla message
commands from bypassing authenticated chat audiences. Names are plain text,
not MiniMessage or command input.

Do not publish real student account files or screenshots in GitHub. Third-party
maps, chat bridges and telemetry need their own access review. Actual Geyser
rendering and console/mobile link handling still require device testing. Anonymous voting/name capture, duplicate-name UI badges,
and a broader privacy review of third-party plugins are not implemented here.

## Deployment and failure behavior

Use `HILL175_AUTH_MODE=microsoft` in the environment file of the Paper service (on the school VM, `~/.config/hill175/mctest.env`).
Missing/invalid configuration, an unreadable/corrupt identity file, unavailable
loopback port or invalid game authentication configuration prevents safe startup.
Microsoft failures reject authentication; there is no development fallback.
Game mutations happen on the server thread; Microsoft calls and identity writes
run off it. Existing verified sessions remain subject to the live session policy
during Microsoft outages.

Public web access goes through a trusted HTTPS proxy to nginx, then over loopback.
Restrict origin ingress to the trusted proxy source IPs and reject unknown
Host/SNI. The nginx allowlist defaults to Cloudflare ranges; configure explicit
CIDRs for the school's actual proxy peers. Origin TLS still requires a server
certificate and key; nginx does not verify inbound proxy client certificates.
The proxy must preserve the canonical hostname, disable caching and avoid
token-bearing query logs. The [IT guide](../operations/microsoft-sso-setup.md)
provides environment and nginx setup details.

## Remaining operational work

Before student rollout, configure Hill's tenant/app/role assignments and host,
install compatible Geyser/Floodgate, and test permitted/rejected users through the
real proxy on both editions. Confirm name disclosure, recovery owners and a dated
retention policy. Automated tests use synthetic tokens and identities; they do
not prove the external configuration or real student eligibility.

There is no automated legacy migration, account unlink/reassignment UI,
Graph entitlement polling, multi-server database, automatic
retention purge or certificate client-credential flow. Preserve development
projects and perform any transfer only after a reviewed proof of both identities,
quota reconciliation and a coherent backup. Never infer ownership from matching
nicknames or emails. Recovery must restore identity mappings, competition data,
plugin version and worlds together; environment secrets are backed up separately.
