# Staff roles and account moderation

The plugin separates ordinary players, staff, moderators and administrators.
These capabilities are server roles and do not require Minecraft operator status.
They are available after sign in. Every Hill permission defaults to off, so
Minecraft operator status grants no Hill staff tools; only the roles below do. Role guidance describes intended behavior; it does not claim that Hill IT has
configured a real tenant or completed a pilot.

| Role | Capabilities |
| :--- | :--- |
| Player | Build in personal/invited campuses, manage their own guests and propose blueprint changes |
| Staff | Player tools, staff information, build replays, blueprint review and legacy campus recovery |
| Moderator | Staff tools, kick, timed or permanent mute and ban, unmute and unban |
| Administrator | Moderator tools, blueprint recovery snapshots and assignment of lower roles |

Staff, moderators and administrators receive `hill175.blueprint.review` for
[reviewing and merging proposals](blueprint-review.md). `/review` opens the
proposal inbox and private highlighted previews directly on the approved
blueprint, with Current/Proposed, navigation and Accept/Deny buttons. Administrators also
receive `hill175.blueprint.backup` for manual blueprint-only recovery snapshots.
Students cannot edit the accepted blueprint directly, and review permission does
not bypass invitations into another student's personal draft. The chat filter
and no-private-messaging policy also apply to staff. **Hill Menu → Replays** uses
`hill175.replay` and the signed-in staff role to show [recorded building sessions](incident-replay.md)
in a separate world without admitting staff to the student's live campus.

In the optional legacy shared-campus mode, staff, moderators and administrators
receive `hill175.campus.rollback` and can use the existing Campus Map recovery
window to preview and restore individual areas. Each restore keeps the existing confirmation, safety snapshot and area
boundary checks. [Recovery instructions](shared-campus.md#staff-recovery)
describe the workflow and the optional LuckPerms permissions for staff restricted
to particular areas. A scoped LuckPerms grant does not grant a general staff role.

## Assigning roles

At the login screen, enter `/admin <password>` or type `/admin` to open the
password form. Then choose and confirm a personal server password, or enter the
existing personal password for that Minecraft account. Completing this step
opens the hub and saves the Administrator grant. The same administrator key can grant access to
multiple accounts. Rotating the password preserves existing grants. To revoke
one, run `hillstaff role <player> player` from the console. The server uses the key in `plugins/Hill175/admin-unlock-key.txt`
unless `HILL175_ADMIN_UNLOCK_SHA256` supplies the password digest.

Microsoft roles come from the validated ID token. Hill IT can define these four
Users/Groups app roles on the same Entra application:

| Environment variable | Default value | Server role |
| :--- | :--- | :--- |
| `HILL175_ENTRA_REQUIRED_ROLE` | `Hill175.Student` | Player |
| `HILL175_ENTRA_STAFF_ROLE` | `Hill175.Staff` | Staff |
| `HILL175_ENTRA_MODERATOR_ROLE` | `Hill175.Moderator` | Moderator |
| `HILL175_ENTRA_ADMINISTRATOR_ROLE` | `Hill175.Administrator` | Administrator |

Members and guests who verify through the Hill directory receive Player access by default.
Role values must be distinct. When a token contains multiple staff roles, the
highest applies. Microsoft sign-in admits the requesting connection using the
Entra role from the validated token. Player sessions renew while the account remains connected and admitted.
Elevated Entra roles require fresh Microsoft verification at token expiry or after 30 minutes, whichever comes first. Local grants and bans continue to apply. Password admission does not
recheck Hill membership or confer elevated Microsoft roles; IT must locally ban
an enrolled identity to revoke its access.
[Microsoft app role instructions](https://learn.microsoft.com/en-us/entra/identity-platform/howto-add-app-roles-in-apps).

On later joins, enter the personal server password in the game or with `/login`.
Each Java profile and Bedrock account has its own password, including when both
belong to one Hill participant. An existing grant without a personal password
opens setup on an authenticated Minecraft account. Offline Java profiles must
first enter the administrator key to set a password. Microsoft administrator
roles assigned by Hill IT still require fresh Microsoft verification.

The console can also appoint an administrator after their first sign in:

```text
hillstaff role <player name> administrator
```

An administrator can appoint staff and moderators in game:

```text
/staff give <target>
/staff revoke <target>
/hillstaff role <target> moderator
/hillstaff role <target> player
```

`/staff give` assigns the local Staff role. `/staff revoke` removes that grant. Both accept a known Minecraft username or a full Hill name, including for offline players. Higher local roles and Microsoft role assignments are preserved.

Players can check their own role with `/hillstaff whoami`. Staff can inspect an
account with `/hillstaff info <target>`. Administrators can manage only lower
roles, and cannot promote anyone to their own level or change their own role.
The console and trusted Microsoft role assignments can appoint administrators.

Local appointments follow the school participant across linked Java and Bedrock
identities. The effective role is the higher of the local appointment and the
current Microsoft app role. To remove a capability completely, remove both grants
where applicable. A local appointment survives Microsoft app role removal until
an operator explicitly removes that appointment. Roles created in development
mode belong only to that game UUID and do not transfer to a school account.

## Moderation commands

| Command | Result |
| :--- | :--- |
| `/hillstaff mute <target> 10m <reason>` | Block public chat and messaging commands for ten minutes |
| `/hillstaff mute <target> permanent <reason>` | Mute until explicitly removed |
| `/hillstaff unmute <target>` | Remove the account mute |
| `/hillstaff ban <target> 7d <reason>` | Block server admission for seven days |
| `/hillstaff ban <target> permanent <reason>` | Ban until explicitly removed |
| `/hillstaff unban <target>` | Remove the account ban |
| `/hillstaff kick <target> <reason>` | Disconnect that participant's current game session |

Durations accept minutes (`m`), hours (`h`) and days (`d`), up to 365 days, or
`permanent`. Reasons are required and must be plain text, up to 240 characters.
Moderators can act only on lower roles. These commands do not grant general
WorldEdit, LuckPerms, filesystem, console or Minecraft operator access.

Type a known Minecraft username or the full Hill directory name, even if the player is offline. For example, `/hillstaff info Neil Huang` lists linked accounts and `/hillstaff ban Neil Huang 7d Griefing` bans that participant. No quotes or IDs are needed. Tab completes names for authorized staff. If two people match, the command stops: choose the intended Minecraft username using `ign:<username>`. Names only select an account; the sanction always uses the resolved account identifier.

In Microsoft mode a ban attaches to the immutable tenant and user object IDs.
Known game aliases are rejected on connection or before school verification.
A fresh alias cannot complete verification or link to that banned school account.
Online aliases lose authenticated gameplay access and are disconnected. A mute
also applies across aliases and survives reconnection. Expiration, unban and
unmute use the same account record. This blocks use of the Hill Minecraft server;
it does not disable the person's Microsoft account or change their Microsoft 365
access. [Microsoft identity claim reference](https://learn.microsoft.com/en-us/entra/identity-platform/id-token-claims-reference).

In Microsoft mode, known aliases always resolve to their canonical participant,
including when targeted explicitly as `game:<UUID>`; that form cannot bypass a
school-account ban. To lift an existing legacy game-only sanction, use `game:<Minecraft username>` as the target for unban or unmute. An unknown explicit `game:<UUID>` target is transport-only.
Development mode has only game UUID sanctions and provides no Microsoft account
ban assurance.

## Names and private storage

The authenticated game identity is its Java UUID or trusted Floodgate XUID,
never a mutable nickname. First-time and returning players enter automatically
after Microsoft browser verification. Players should open only their own private
sign-in link: whoever completes Microsoft sign-in with the link verifies the
requesting connection. An existing server password still works in the native
password form or with `/login <password>` without SSO.
Use `/verify reset` in the lobby to verify the Hill account before setting or
replacing an optional server password.

School mode continues to use the sanitized Microsoft `name` claim in chat and the
player list. Verified viewers see the school name
in the overhead nameplate. Unverified viewers cannot see those names. The Minecraft profile
and transport UUID remain unchanged. Names do not control authorization. Actual
Java and Bedrock presentation with Hill accounts still needs the tenant pilot.

Roles, sanctions, known game aliases and the moderation
audit are written atomically to `plugins/Hill175/moderation.json`. The file is
private, process locked and excluded from Git. Moderation writes run away from
the game thread. Invalid storage prevents startup. A persistence failure stops
Paper rather than reporting an unsaved sanction as successful. Sanctions apply
after durable storage, and the command acknowledges successful storage.

Back up this file together with `school-identities.json`, competition records and
worlds. Restoring an older moderation record can restore older bans and role
assignments. The audit retains the actor, account, action, time, reason and expiry;
review its retention with the school's account retention policy.
Keep `commands.log: false` in `spigot.yml` because
authentication commands contain private credentials. The plugin requires this
setting before enabling admission.

Use the Hill moderation commands for school account sanctions. Vanilla bans and
third party commands operate outside this school participant system and cannot
provide the same alias guarantees.
