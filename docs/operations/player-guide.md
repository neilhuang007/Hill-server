# Player workflow

Looking to download your map, invite friends, find something to play or get a build approved? Start with the [player Q&A](player-faq.md).

## Which version should I launch?

On the Hill School network, open **Multiplayer → Add Server** in Java Edition **26.4** and enter `java.thehill.org`. No mod, special launcher, or downgrade is needed. If school DNS does not resolve the hostname, use `10.99.47.102:25565` on the school network. Java 26.2 and 26.3 clients can still join the same world, as can older clients such as 1.21.11. The world itself runs on 26.2, so joining with 26.4 does not add 26.4 blocks or features.

For Bedrock Edition, use `bedrock.thehill.org` on port `19132`. Most devices update Bedrock through their store rather than offering Java's version picker. The school server supports Bedrock **26.40–26.70**, including the current store release.

## School sign-in

On Java or Bedrock, open the private sign-in link shown in the lobby and sign in to your Hill Microsoft account **in the browser**. Only open your own link and do not share it: whoever signs in with it verifies the Minecraft connection that requested it. The browser shows which connection was verified. Return to Minecraft to continue. This works on your first visit and when you return. If you close the form, use `/hillmenu` to reopen it or type `/verify` to show your link.

You do not need a server password to sign in with Microsoft. You can still use an existing server password, or type `/verify reset` in the sign-in lobby to set or replace one. Choose a server password different from your Microsoft password, and never enter your Microsoft password in Minecraft. If you use another Minecraft account, sign in with the same Hill account to reach **the same campus**. Any server password you set belongs to that Minecraft account. Other signed-in players see your school directory name.

## Save your own campus

Type `/download` after signing in. Read the personal-use terms and select **Accept** or **Decline** in chat (Bedrock also offers a form). Accepting prepares your own edited campus, even if you are visiting a friend. The private link lasts 15 minutes. Extract the `world` folder into Java Edition 26.2's `saves` folder. The Java ZIP is not a Bedrock world import. Keep the file and link private.

## Using the Hill Menu

Your campus hotbar starts with four tools: the **Undo** clock (slot 6), the **Hill
Menu** compass (slot 7), the **Send My Build** emerald (slot 8) and the campus **map**
(slot 9). You can move them between your hotbar, inventory and offhand. These tools
stay with you: you can't drop them or put them in containers. Temporary controls
for selecting or reviewing a build stay in place until you finish.

The **Hill Menu** is a Hypixel-style chest. Open it with the compass, `/hillmenu`, or by
sneaking and using an empty hand on a block. In the sign in lobby, use an empty hand on
the floor. Your head at the top shows your build status. Bedrock players get the same
choices as a form.

| Item | Opens |
| --- | --- |
| **My Campus** (grass) | Takes you to your own campus. |
| **Shared Blueprint** (beacon) | Fly through the shared Hill campus that every campus copies. Look only; the barrier takes you back. |
| **Friends** (head) | Invite friends, answer invitations, manage guests, visit friends' campuses. |
| **Reset My Campus** (TNT) | After an "Are you sure?" check, your campus matches the newest shared blueprint again. |
| **Help** (book) | Rules, how to play, and the campus map download. |
| **Replays** (clock, staff only) | Choose a player, including an offline player, to watch their recorded building sessions. |
| **Staff** (spyglass) | **Review Builds**, **Edit Blueprint**, **Roll Back Blueprint** and other staff tools (staff only). |

Every page has **Go Back** and **Close** in the bottom row and only shows items that
apply right now. Removing a guest or leaving a campus asks "Are you sure?" first.
`/party` opens the Friends page directly.

1. Choose **My Campus** to build in your own copy. **Friends** → **Invite a Friend**
   lets another student help there. You own the review request, including your
   guests' edits.
   The **clock** in your hotbar undoes your block edits from the last 15 seconds.
2. Right-click the **Send My Build** emerald in your hotbar. Gray boxes show what
   you changed, and you can fly through walls. Fly to one corner of your build and
   right-click the **Box Corner**, then fly to the opposite corner and right-click
   again. A green box appears. Right-click **Send**, or **Cancel** to stop. Your
   hotbar comes back afterwards.
3. Keep building while a moderator looks. Only the snapshot is sent, and sending
   again replaces the waiting request.
4. Approved builds join the shared blueprint and reach every campus automatically,
   including while you are offline. Click **Show Me** in the chat notice to see blue
   boxes around the update.
5. If the blueprint changed a block that you also changed, you fly to each pink box
   and right-click **Keep Mine** or **Use Blueprint's**.

Staff choose Hill Menu → **Staff** → **Review Builds**, or type `/review`. Each waiting
build opens on the shared blueprint, visible only to the reviewer, with green boxes
around it and pink boxes at conflicts. The hotbar holds **Accept** and **Reject**,
and the next build opens after each decision. When you return to **My Campus**
after using staff tools, you resume where you left off if the spot is still safe.

Right-click the campus map in your hotbar to see the illustrated school map, and
click a number on it to go there. The map image downloads once after you join. If
you turn it off, a list of buildings appears instead.

Public chat is filtered, and private-message and party-chat commands are disabled.
See [campus parties](campus-parties.md), [blueprint review](blueprint-review.md)
and [chat safety](chat-safety.md) for details. Existing shared campus saves and
competition entries are preserved. The entry/camera sections below describe the
legacy competition workflow rather than personal-campus guest permissions.

The deployed demo remains in development mode until Hill IT configures Microsoft
sign-in. The server tells you which authentication flow to use.

With build replays enabled, signed-in movement and block edits are recorded for staff review. Staff watch a separate reconstruction; they do not enter or change your live campus. Recordings normally expire after seven days.

## Get supplies and place a block

Use `/campus home` to return to **My Campus**. These commands work only while
you are building in Creative mode on your own campus. Invited friends can still
build by hand.

* `/give @s bricks 16` adds 16 bricks to your inventory. Use `@s` or your own
  player name. Leave out the count for one item, or request up to one normal
  stack. If your inventory is almost full, you receive only what fits.
* `/setblock ~ ~2 ~ glass keep` places glass two blocks above your feet if
  the space is empty. Each `~` means your current coordinate. You can also use
  whole coordinates. Omit `keep` or use `replace` to replace an ordinary block.
* `/setblock ~ ~2 ~ air` removes that block. Use `/campus undo` to undo eligible
  edits from the last 15 seconds.

The target must be in your building area. Move closer if it has not loaded.
You cannot use `/setblock` on protected blocks or blocks with stored data such
as chests and signs. Use plain item names without custom data for `/give`.

## WorldEdit in your campus

In **My Campus**, use `//wand` to get the WorldEdit wooden axe. Left-click one
corner block and right-click the opposite corner. You can also stand at opposite
corners and use `//pos1` and `//pos2`. Use `//size` to check the selection, then
`//set <block>`, `//replace <from> <to>`,
`//walls <block>`, or `//faces <block>`. `//copy` and `//paste` copy blocks;
`//paste -a` skips air. Use `//undo` or `//redo` for WorldEdit changes.

Each operation is limited to 16,384 blocks. WorldEdit skips protected blocks,
including blocks with saved data such as signs and chests. Only the campus owner
can use these commands, and only in their own campus. To share a build, use
**Send My Build** as usual. WorldEdit must be installed on the server.

## Entering your campus

Players stay signed in while connected as long as the server still allows the account. Staff using an elevated Microsoft role sign in again when that verification expires. If you reconnect, sign in again with Microsoft or your existing server password.

Authenticate your Java and Bedrock accounts using the same Hill account to share
your personal campus, guest invitations and legacy competition ownership. Only one linked account may play at a time. Bedrock requires operators to
install Geyser/Floodgate; see the [IT guide](microsoft-sso-setup.md).

After sign-in every player arrives in the hub. **My Campus**
takes you to your own campus with its building tools. Choose **Blueprint** or type
`/blueprint visit` to explore the shared blueprint without creating a personal campus.
The visit is read-only. `/hub` returns you to the hub. The first time you arrive in your own campus each visit, chat privately lists your building tools and reminds you that `/hub` goes back.

## Play minigames

After signing in, use the **Minigames** guide in the hub. On Java, right click the guide. On Bedrock, use your normal interact control. You can also type `/play` to see the six games.

* **Spleef:** Dig the snow out from under your rivals beside Wendell. Last player standing wins.
* **TNT Jump:** Use the gold launch plates on the Athey and Wendell courts to clear gaps as the floor disappears.
* **TNT Run:** Keep moving across the crumbling layers beside Athey or Wendell.
* **Block Party:** At Athey’s Winter Ball, find the called color before the other tiles drop.
* **Parkour:** Hill Rooftop Run is a medium-difficulty course of about four to six minutes across nine checkpoints. Start on the Quad in front of Athey, climb the porch planters and scaffold to the cornice, and follow Athey’s ridge over the chimneys to the cupola. Continue down an iron fire escape, cross the garden, and climb the Alumni Chapel’s buttresses to finish on the chapel tower’s stair turret. Sparks mark the next landing. If you fall below the current section or stray far from the route, you return to your last checkpoint. The **Back to checkpoint** compass in your hotbar does the same on demand, and there is no fall damage.
* **Hill Grand Prix:** Queue with `/play f1_boats`. Race three laps of ice through the V79 campus, from Athey’s north lawn past the Quad, Hunt Hill, the Center for the Arts, the Bubble Steps and the Wendell Skyway. The race starts when the five start lights go out after a 12-second countdown. Boost pads add speed on the lit blue-ice lane, and DRS zones open when you are within about a second of the car ahead. The Hunt Hill bubble pool hops you down the hill, and the Bubble Steps jump you up four tiers to the skyway: drive straight over each striped pad. If you leave the track or fall out of your boat, you return to the last gate you passed in a new boat. First driver across the line after three laps wins.
* **Leaderboards:** Next to the hub spawn, floating boards show the ten best Hill Rooftop Run times and the ten fastest Hill Grand Prix races, with the fastest lap.

Parkour starts immediately, and the Hill Grand Prix runs as a solo time trial when you are the only player online. The other games need at least two players. While waiting in the hub, use the red **Leave Queue** dye or type `/leave` to drop out.

The round takes place in an arena world on the Hill server. Players and spectators return to the hub with their items when the round ends. You can leave early with `/hub` or `/leave`.

## Development demo

Join with a supported Java release. In the authentication lobby, register a unique event password with
`/register <password> <repeatPassword>`. The server reads your Minecraft name
automatically, including Bedrock's account prefix. Returning players use
`/login <password>`. Never use a school/Microsoft password here. Command arguments
are not broadcast; the deployed Spigot configuration disables console command
logging, but the player's own command history can retain them.

## Legacy competition entries

After authentication, use the Competition Compass or the category guides.
Bedrock opens native buttons sized for touch and controllers; Java uses inventory
menus. Start a project, build, then take photos. Titles and descriptions are
optional and can be added later through **Build Options → Edit Details**.

* **Journey:** a 64×64 outdoor plot for a Hill spot or landmark.
* **Place:** choose one of seven campus areas, review its boundaries, then choose
  **Build Here**. Your private V54 copy preserves the original campus terrain.
  **Build Options → Build Boundary** lists the exact editable rectangles.
  **Choose a Single Building** also offers the earlier building selection map.
  Existing building projects and earlier 32×32 Place entries are preserved.
* **People:** a private campus copy for recreating a Hill scene.

The held Java map shows numbered footprints and your position and heading.
Open the map inside a campus build to choose a destination. Both editions provide a
**Go here** action for buildings within your project's available visiting area.
Creating a project takes you straight to the build, without a details form.

Each participant can join at most two entries in different categories, with at
most two members per entry. Microsoft mode applies those limits to the school
participant across all linked accounts. Demo accounts remain nickname-based.

Owners build in Creative mode inside their entry; visits and submitted entries
are read-only. **Build Options → Project Settings** groups reset, delete, and
category changes, with confirmations. Submission remains a separate action.
Use **Build Options → Team** to invite an online student. The invited student
opens the Competition Compass and chooses **Accept Team Invite**. Team members
share the same private build and submission. Leaving a team asks for confirmation.
The approved Hill command policy applies in both school and development modes. Private messages and emotes are blocked.

## Legacy and utility commands

The personal-campus commands are listed above. These utility and legacy project
commands remain available, with personal campus reset/delete/team conversion
blocked to preserve permanent ownership.

| Command | Purpose |
| --- | --- |
| `/verify` | Show your private Microsoft sign-in link in the school lobby |
| `/verify reset` | Verify your Hill account in the school lobby to set or replace an optional server password |
| `/register <password> <repeatPassword>` | Register for the development demo |
| `/login [password]` | Open the password form, or sign in with the server password for this Minecraft account. Prefer the form on shared devices: a client can save typed commands in its history. |
| `/competition` | Open competition menus |
| `/hub` | Return to exhibition hub |
| `/rules` | Read rules |
| `/entry create <journey\|place\|people>` | Create an entry |
| `/entry home`, `/entry visit` | Go to your entry or browse others |
| `/entry map` | Open building selection or campus navigation |
| `/entry reset`, `/entry delete`, `/entry switch <category>` | Manage build space |
| `/entry title <text>`, `/entry description <text>` | Edit submission information |
| `/entry submit`, `/entry unlock` | Competition entries: capture/publish/lock or reopen. In a personal campus: Send My Build, or cancel the waiting request |
| `/team invite <nickname>`, `/team accept <nickname>`, `/team leave` | Manage teammates |
| `/camera save <1-3>`, `/camera list`, `/camera remove <1-3>` | Manage saved views |
| `/camera preview [1-3]`, `/camera exit` | Preview or leave a saved view |

## Cameras

Right-click Capture Camera View to save the current position and angle, up to three
poses. Each marker includes a floating eye item and a label; click it to preview.
You can fly outside your editable area for an exterior shot: Place buildings have
up to 96 extra blocks of photo space, clipped to the installed campus, while
shared plots have a 24-block margin. Editing remains limited to your project.
Outside the editing boundary, owners retain flight and their camera tools.
The view locks and **Exit Camera Preview**
is selected in the hotbar; use it to return. `/camera exit` is also available.
Owners have a separate remove-current-camera item; visitors cannot remove poses.

Camera views are saved in the game. Replacing or removing a saved view requires confirmation.
Save at least one view, then choose **Submit Entry** to lock your build for review.
Use `/entry unlock` to resume editing.

Resetting/deleting/switching an entry changes its build space. Template upgrades
preserve existing People worlds until an explicit entry reset or replacement.
See [smoke tests](../SMOKE_TEST.md) for the full behavior checklist.
