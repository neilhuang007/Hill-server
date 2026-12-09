// Run against the local Paper fixture. See docs/operations/minigame-server.md.
import assert from "node:assert/strict";
import { createRequire } from "node:module";
import path from "node:path";
import { setTimeout as delay } from "node:timers/promises";
import { fileURLToPath } from "node:url";

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const require = createRequire(import.meta.url);
const mineflayer = require(process.env.HILL175_SMOKE_BOT_ROOT ?? path.join(root, "runtime/smoke-bot/mineflayer"));
const port = Number(process.env.HILL175_SMOKE_HUB_PORT ?? 25961);
const host = "127.0.0.1";
const stamp = Date.now().toString().slice(-8);
const password = "Snow" + stamp + "!";
const players = [];
let closing = false;

async function until(test, label, timeout = 40000) {
    const deadline = Date.now() + timeout;
    while (true) {
        for (const peer of players) assert.ifError(peer.failure);
        if (test()) return;
        if (Date.now() >= deadline) {
            const state = players.map(({name, world, bot}) =>
                [name, world, bot.entity?.position.toString(), bot.game?.gameMode, bot.heldItem?.name].join(" "));
            throw new Error("Timed out waiting for " + label + ". " + state.join(" | "));
        }
        await delay(50);
    }
}

function plainText(tag) {
    if (tag?.type === "string") return tag.value;
    if (tag?.type !== "compound") return "";
    const {text, extra} = tag.value;
    const children = extra?.value;
    return plainText(text) + (children?.value ?? []).map(value => plainText({type: children.type, value})).join("");
}

function player(name) {
    const bot = mineflayer.createBot({host, port, username: name, auth: "offline", version: "26.2", plugins: {team: false}});
    const connection = bot._client;
    const peer = {name, bot, connection, messages: [], reveals: [], starts: 0, logins: 0, joins: 0, explosions: 0, authSent: 0};
    players.push(peer);
    function fail(reason) {
        if (!closing) peer.failure ??= new Error(name + " " + reason);
    }
    connection.on("success", () => { peer.logins++; });
    connection.on("login", packet => {
        peer.joins++;
        peer.world = packet.worldState.name;
    });
    connection.on("respawn", packet => { peer.world = packet.worldState.name; });
    connection.on("transfer", () => fail("received a transfer packet"));
    connection.on("kick_disconnect", () => fail("received a disconnect packet"));
    connection.on("disconnect", () => fail("received a disconnect packet"));
    connection.on("explosion", () => { peer.explosions++; });
    bot.once("spawn", () => { peer.spawned = true; });
    bot.on("end", reason => fail("disconnected: " + reason));
    bot.on("kicked", reason => fail("was kicked: " + JSON.stringify(reason)));
    bot.on("error", error => fail(error.message));
    let titleStay = 0;
    connection.on("set_title_time", packet => { titleStay = packet.stay; });
    connection.on("set_title_text", packet => {
        const text = plainText(packet.text);
        if (/^[A-Z]+(?: [A-Z]+)*!$/.test(text) && text !== "ELIMINATED!") {
            peer.reveals.push({text, stay: titleStay});
        }
    });
    bot.on("messagestr", line => {
        peer.messages.push(line);
        if (line.includes("Block Party starts with")) peer.starts++;
        if (peer.hubInventory && /\/(login|register) <password>/.test(line)) fail("was prompted to sign in again");
    });
    // The pinned Mineflayer fork divides modern lpVec3 velocities by 8000.
    connection.on("entity_velocity", packet => {
        if (bot.entity?.id === packet.entityId) queueMicrotask(() => {
            const {x, y, z} = packet.velocity;
            bot.entity.velocity.set(x, y, z);
        });
    });
    return peer;
}

function guide(bot) {
    return Object.values(bot.entities).find(entity => entity.username === "HillMinigames");
}

function hasItem(bot, name) {
    return bot.inventory.items().some(item => item.name === name);
}

function inventory(bot) {
    return bot.inventory.items().map(({name, slot, count}) => ({name, slot, count}));
}

function isInHub(peer) {
    const {bot} = peer;
    const npc = guide(bot);
    return peer.world === "minecraft:hill_hub" && npc
        && bot.entity.position.distanceTo(npc.position) < 3.5 && hasItem(bot, "compass");
}

function assertConnection(peer) {
    assert.ifError(peer.failure);
    assert.equal(peer.logins, 1, peer.name + " protocol logins");
    assert.equal(peer.joins, 1, peer.name + " Join Game packets");
    assert.equal(peer.authSent, 1, peer.name + " sign in commands");
    assert.equal(peer.bot._client, peer.connection);
    assert.equal(peer.connection.socket, peer.socket, peer.name + " original TCP socket");
    assert.ok(!peer.socket.destroyed);
}

async function signIn(peer) {
    const {bot} = peer;
    await until(() => peer.spawned, peer.name + " initial spawn");
    await until(() => peer.messages.some(line => line.includes("/register <password>")), peer.name + " registration prompt");
    peer.socket = peer.connection.socket;
    peer.authSent++;
    bot.chat("/register " + password + " " + password);
    await until(() => isInHub(peer), peer.name + " to sign in and receive the hub compass");
    await delay(400);
    peer.hubInventory = inventory(bot);
    assertConnection(peer);
}

async function queue(peer, game) {
    const {bot} = peer;
    const npc = guide(bot);
    assert.ok(npc && bot.entity.position.distanceTo(npc.position) < 3.5, "Place the fixture guide within reach of hub spawn");
    await bot.lookAt(npc.position.offset(0, 1.2, 0));
    bot._client.write("use_entity", {target: npc.id, hand: 0, location: {x: 0, y: 1, z: 0}, usingSecondaryAction: false});
    await until(() => bot.currentWindow, "the Java game selector");
    const slots = bot.currentWindow.slots.slice(0, bot.currentWindow.inventoryStart);
    const slot = slots.findIndex(item => item && JSON.stringify(item.customName ?? "").includes(game));
    assert.ok(slot >= 0, game + " is in the game selector");
    await bot.clickWindow(slot, 0, 0);
    await until(() => hasItem(bot, "barrier"), "the exit barrier");
    assert.deepEqual(bot.inventory.items().map(item => item.name), ["barrier"]);
}

async function returned(peers, label) {
    await until(() => peers.every(isInHub), label);
    for (const peer of peers) {
        assert.deepEqual(inventory(peer.bot), peer.hubInventory, peer.name + " restored hub inventory");
        assertConnection(peer);
    }
}

async function walk(bot, target, done, label, timeout = 5000) {
    await bot.lookAt(target.offset(0, bot.entity.height, 0), true);
    let reached = false;
    function check() {
        if (!done()) return;
        reached = true;
        bot.setControlState("forward", false);
    }
    bot.on("physicsTick", check);
    bot.setControlState("forward", true);
    try {
        check();
        await until(() => reached, label, timeout);
    } finally {
        bot.removeListener("physicsTick", check);
        bot.setControlState("forward", false);
    }
}

async function jumpTnt(peer, other) {
    const {bot} = peer;
    bot.setQuickBarSlot(0);
    await until(() => bot.entity.onGround, "the TNT starting deck to settle");
    const edge = bot.entity.position.offset(3, 0, 0);
    await walk(bot, edge, () => bot.entity.position.x > edge.x - 0.35, "the racer to line up with a bare TNT tile");
    await until(() => Math.abs(bot.entity.velocity.x) < 0.03, "the racer to stop moving sideways");
    const base = bot.entity.position.floored();
    const plate = base.offset(0, 0, -12 - base.z);
    await until(() => bot.blockAt(plate)?.name === "stone_pressure_plate", "a pressure plate at the starting row");
    assert.equal(bot.heldItem?.name, "stone_pressure_plate");
    assert.equal(bot.blockAt(plate.offset(0, -1, 0))?.name, "tnt");
    const explosions = [peer.explosions, other.explosions];
    const target = plate.offset(0.5, 0, 0.5);
    const bareTnt = plate.offset(0, -1, 3);
    await until(() => bot.blockAt(bareTnt)?.name === "tnt", "the bare TNT tile to load");
    assert.equal(bot.blockAt(bareTnt.offset(0, 1, 0))?.name, "air");
    const count = bot.heldItem.count;
    await walk(bot, target, () => bot.entity.position.z > -13.1, "the edge of the TNT starting deck");
    const up = plate.offset(0, 1, 0).minus(plate);
    await bot._placeBlockWithOptions(bot.blockAt(bareTnt), up, {delta: up.offset(0.5, 0, 0.05), forceLook: true});
    await until(() => other.bot.blockAt(bareTnt.offset(0, 1, 0))?.name === "stone_pressure_plate"
        && bot.heldItem?.count === count - 1, "a player to place a pressure plate on bare TNT");

    const launches = [];
    function recordLaunch(packet) {
        if (packet.entityId === bot.entity.id && packet.velocity.y > 0.5) launches.push(packet.velocity.y);
    }
    bot._client.on("entity_velocity", recordLaunch);
    await bot.lookAt(target.offset(0, bot.entity.height, 0), true);
    bot.setControlState("forward", true);
    bot.setControlState("jump", true);
    try {
        await until(() => bot.entity.position.y > 97.2, "the racer to jump toward a plate");
        bot.setControlState("jump", false);
        await until(() => bot.entity.position.z >= -12.55, "the racer to reach the plate");
        bot.setControlState("forward", false);
        await until(() => other.bot.blockAt(plate.offset(0, -1, 0))?.name === "air"
            && other.bot.blockAt(plate)?.name === "air" && launches.length > 0,
            "the first plate to consume its TNT and launch the racer");
        bot.setControlState("forward", true);
        await until(() => bot.entity.position.z >= -10.5, "the racer to approach the player placed plate");
        bot.setControlState("forward", false);
        await until(() => other.bot.blockAt(bareTnt)?.name === "air"
            && other.bot.blockAt(bareTnt.offset(0, 1, 0))?.name === "air" && launches.length > 1,
            "the player placed plate to consume its TNT and launch the racer");
    } finally {
        bot._client.removeListener("entity_velocity", recordLaunch);
        bot.clearControlStates();
    }
    await returned([peer, other], "the TNT Jump round to end automatically");
    assert.deepEqual([peer.explosions, other.explosions], explosions, "no explosion after activating the TNT pressure plate");
}

async function checkpoint(bot) {
    // The first section of Parkour Masters is a straight northbound lane.
    const landings = [8.5, 5.5, 3.5, 1.5, -0.5, -2.5, -4.5, -6.5, -9.5,
        -13.5, -16.5, -19.5, -22.5, -25.5, -27.5];
    await until(() => bot.entity.onGround, "the parkour spawn to settle");
    assert.ok(Math.abs(bot.entity.position.z - landings[0]) < 0.2);
    const target = bot.entity.position.offset(0, bot.entity.height, -20);
    await bot.lookAt(target, true);
    let index = 1;
    let phase = "approach";
    function step() {
        const {position, velocity, onGround} = bot.entity;
        let from = landings[index - 1];
        let destination = landings[index];
        if (phase === "airborne" && onGround && Math.abs(position.y - 96) < 0.02
                && Math.abs(position.z - destination) < 0.85) {
            if (++index === landings.length) {
                bot.clearControlStates();
                bot.removeListener("physicsTick", step);
                return;
            }
            phase = "approach";
            from = landings[index - 1];
            destination = landings[index];
        }
        const sprint = from - destination > 2.5;
        if (phase === "approach" && position.z > Math.floor(from) + 0.35) {
            bot.setControlState("forward", true);
            bot.setControlState("back", false);
            bot.setControlState("sprint", sprint);
            return;
        }
        if (phase === "approach") {
            phase = "takeoff";
            bot.setControlState("jump", true);
        }
        if (phase === "takeoff" && position.y > 96.2) {
            phase = "airborne";
            bot.setControlState("jump", false);
        }
        const desired = Math.min(sprint ? 0.28 : 0.20, (position.z - destination) / 3);
        const forward = phase === "takeoff" || -velocity.z < desired - 0.015;
        bot.setControlState("forward", forward);
        bot.setControlState("back", phase === "airborne" && -velocity.z > desired + 0.025);
        bot.setControlState("sprint", sprint && forward);
    }
    bot.on("physicsTick", step);
    try {
        await until(() => index === landings.length, "the racer to reach the first Parkour checkpoint", 25000);
    } finally {
        bot.removeListener("physicsTick", step);
        bot.clearControlStates();
    }
    await delay(250);
    const from = bot.entity.position.clone();
    let falling = false;
    let recovered = false;
    function recoveryTeleport() {
        const {y, z} = bot.entity.position;
        if (falling && Math.abs(z + 27.5) < 0.15 && y >= 96 && y <= 97) {
            recovered = true;
            bot.clearControlStates();
        }
    }
    bot.on("forcedMove", recoveryTeleport);
    try {
        await walk(bot, from.offset(0, 0, -7), () => {
            falling ||= bot.entity.position.y < 95;
            return recovered;
        }, "the racer to fall and respawn at the reached checkpoint");
    } finally {
        bot.removeListener("forcedMove", recoveryTeleport);
    }
}

async function dance(peers) {
    const [first] = peers;
    let previousTime = Infinity;
    for (let round = 0; round < 3; round++) {
        const reveals = () => first.reveals.slice(first.danceStart).filter(({text}) => {
            const name = text.slice(0, -1).toLowerCase().replaceAll(" ", "_") + "_wool";
            return first.bot.registry.blocksByName[name];
        });
        await until(() => reveals().length > round, "the published BlockParty plugin to call color " + (round + 1));
        const {text, stay} = reveals()[round];
        assert.ok(stay > 0 && stay < previousTime, "BlockParty reaction time shortens each round");
        previousTime = stay;
        if (round === 2) return;
        const name = text.slice(0, -1).toLowerCase().replaceAll(" ", "_") + "_wool";
        const otherTile = first.bot.findBlock({
            matching: block => block.name.endsWith("_wool") && block.name !== name,
            maxDistance: 24,
            useExtraInfo: block => block.position.y === 96
        });
        assert.ok(otherTile, "the published arena includes multiple floor colors");
        await Promise.all(peers.map(async ({bot}) => {
            await until(() => hasItem(bot, name), "the announced wool to enter the hotbar");
            const tile = bot.findBlock({matching: bot.registry.blocksByName[name].id, maxDistance: 24,
                useExtraInfo: block => block.position.y === 96});
            assert.ok(tile, "the announced wool appears on the dance floor");
            const target = tile.position.offset(0.5, 1, 0.5);
            if (bot.entity.position.distanceTo(target) > 0.25) {
                await walk(bot, target, () => bot.entity.position.distanceTo(target) < 0.25,
                    "the player to reach the announced color");
            }
        }));
        await until(() => first.bot.blockAt(otherTile.position)?.name === "air", "the other colors to drop");
        assert.ok(peers.every(({bot}) => bot.blockAt(bot.entity.position.floored().offset(0, -1, 0))?.name === name));
    }
}

async function play(game, peers) {
    const [peer, other] = peers;
    const {bot} = peer;
    const floor = bot.entity.position.floored().offset(0, -1, 0);
    if (game === "Spleef") {
        const slot = bot.inventory.slots.slice(36, 45).findIndex(item => item?.name === "stone_shovel");
        bot.setQuickBarSlot(slot);
        assert.equal(bot.heldItem?.name, "stone_shovel");
        const tile = floor.offset(0, 0, 1);
        await until(() => bot.blockAt(tile)?.name === "snow_block", "the nearby Spleef snow to load");
        await bot.dig(bot.blockAt(tile));
        await until(() => other.bot.blockAt(tile)?.name === "air", "the opponent to see the missing snow");
    } else if (game === "TNT Run") {
        const target = bot.entity.position.offset(0, 0, 3);
        await walk(bot, target, () => bot.blockAt(floor)?.name === "air", "the tile behind the runner to crumble");
    } else if (game === "Block Party") {
        await dance(peers);
    } else if (game === "TNT Jump") {
        await jumpTnt(peer, other);
    } else if (game === "Parkour") {
        await checkpoint(bot);
    }
}

try {
    const peers = [player("Frost" + stamp), player("Snow" + stamp)];
    const [first] = peers;
    await Promise.all(peers.map(signIn));
    await queue(first, "Spleef");
    first.bot.chat("/party home");
    await until(() => first.messages.some(line => line.includes("Use Exit Queue before leaving the hub")), "campus travel to be held");
    const exitSlot = first.bot.inventory.slots.slice(36, 45).findIndex(item => item?.name === "barrier");
    first.bot.setQuickBarSlot(exitSlot);
    await delay(250);
    first.bot.activateItem();
    await returned([first], "hub inventory restoration after Exit Queue");
    console.log("PASS NPC menu, queue inventory, campus travel guard and Exit Queue");

    const games = [
        {name: "Spleef", center: 0, item: "stone_shovel", leave: "/leave"},
        {name: "TNT Jump", center: 160, item: "stone_pressure_plate"},
        {name: "TNT Run", center: 320, leave: "/hub"},
        {name: "Block Party", center: 480, leave: "/leave"},
        {name: "Parkour", center: 640, leave: "/hub"}
    ];
    for (const game of games) {
        if (game.name === "Block Party") first.danceStart = first.reveals.length;
        const starts = peers.map(peer => peer.starts);
        await Promise.all(peers.map(peer => queue(peer, game.name)));
        await until(() => peers.every(({bot, world, starts: count}, index) =>
            world === "minecraft:hill175_arenas"
            && Math.abs(bot.entity.position.x - game.center) < 15
            && Math.abs(bot.entity.position.y - 97) < 1.5
            && bot.blockAt(bot.entity.position.floored().offset(0, -1, 0))
            && (!game.item || hasItem(bot, game.item))
            && (game.name !== "Block Party" || count === starts[index] + 1)), game.name + " to start", 65000);
        await play(game.name, peers);
        if (game.leave) first.bot.chat(game.leave);
        if (game.name === "Parkour") peers[1].bot.chat("/leave");
        if (game.leave) await returned(peers, "both players to return from " + game.name);
        console.log("PASS " + game.name + " gameplay and hub return on the same signed in connection");
    }
} finally {
    closing = true;
    for (const {bot} of players) bot.quit();
}
