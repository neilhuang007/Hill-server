// Run against two local Paper fixtures. See docs/operations/minigame-server.md.
import assert from "node:assert/strict";
import { createRequire } from "node:module";
import path from "node:path";
import { setTimeout as delay } from "node:timers/promises";
import { fileURLToPath } from "node:url";

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const require = createRequire(import.meta.url);
const mineflayer = require(process.env.HILL175_SMOKE_BOT_ROOT ?? path.join(root, "runtime/smoke-bot/mineflayer"));
const hub = Number(process.env.HILL175_SMOKE_HUB_PORT ?? 25961);
const arena = Number(process.env.HILL175_SMOKE_ARENA_PORT ?? 25962);
const host = "127.0.0.1";
const stamp = Date.now().toString().slice(-8);
const password = "Snow" + stamp + "!";
let closed = false;
const clients = new Set();

async function until(test, label, timeout = 40000) {
    const deadline = Date.now() + timeout;
    while (!test()) {
        if (Date.now() >= deadline) throw new Error("Timed out waiting for " + label);
        await delay(100);
    }
}

function client(name, port) {
    const bot = mineflayer.createBot({host, port, username: name, auth: "offline", version: "26.2", plugins: {team: false}});
    clients.add(bot);
    bot.on("end", () => clients.delete(bot));
    return bot;
}

function connect(peer, port, transferred = false) {
    const bot = client(peer.name, port);
    peer.port = port;
    peer.bot = bot;
    peer.spawned = false;
    const connection = bot._client;
    // The pinned bot library exposes transfer and cookie packets but does not follow them.
    const write = connection.write.bind(connection);
    connection.write = (name, packet) => write(name, transferred && name === "set_protocol"
        ? {...packet, nextState: 3} : packet);
    connection.on("store_cookie", packet => peer.cookies.set(packet.key, packet.value));
    connection.on("cookie_request", packet => connection.write("cookie_response",
        {key: packet.cookie, value: peer.cookies.get(packet.cookie) ?? null}));
    // In protocol 26.2 lpVec3 already decodes velocity in blocks per tick. The pinned
    // Mineflayer fork still divides these components by 8000 as for the old short fields.
    connection.on("entity_velocity", packet => {
        if (bot.entity?.id === packet.entityId) queueMicrotask(() => {
            const {x, y, z} = packet.velocity;
            bot.entity.velocity.set(x, y, z);
        });
    });
    connection.on("transfer", async packet => {
        assert.equal(packet.host, host);
        assert.equal(packet.port, port === hub ? arena : hub);
        bot.quit();
        await delay(350);
        if (!closed) connect(peer, packet.port, true);
    });
    bot.on("spawn", () => { peer.spawned = true; });
    bot.on("messagestr", line => peer.messages.push(line));
    bot.on("kicked", reason => console.error(peer.name, JSON.stringify(reason)));
}

function player(name) {
    const peer = {name, cookies: new Map(), messages: []};
    connect(peer, hub);
    return peer;
}

function guide(bot) {
    return Object.values(bot.entities).find(entity => entity.username === "HillMinigames");
}

async function signIn(peer, register) {
    await until(() => peer.port === hub && peer.spawned, peer.name + " to arrive at the hub");
    await delay(500);
    peer.bot.chat(register ? "/register " + password + " " + password : "/login " + password);
    await until(() => guide(peer.bot) && peer.bot.inventory.items().some(item => item.name === "compass"),
        peer.name + " to sign in and receive the hub compass");
    await delay(400);
}

async function queue(peer, game) {
    const bot = peer.bot;
    const npc = guide(bot);
    assert.ok(npc && bot.entity.position.distanceTo(npc.position) < 3.5, "Place the fixture guide within reach of hub spawn");
    await bot.lookAt(npc.position.offset(0, 1.2, 0));
    bot._client.write("use_entity", {target: npc.id, hand: 0, location: {x: 0, y: 1, z: 0}, usingSecondaryAction: false});
    await until(() => bot.currentWindow, "the Java game selector");
    const slots = bot.currentWindow.slots.slice(0, bot.currentWindow.inventoryStart);
    const slot = slots.findIndex(item => item && JSON.stringify(item.customName).includes(game));
    assert.ok(slot >= 0, game + " is in the game selector");
    await bot.clickWindow(slot, 0, 0);
    await until(() => bot.inventory.items().some(item => item.name === "barrier"), "the exit barrier");
    assert.deepEqual(bot.inventory.items().map(item => item.name), ["barrier"]);
}

async function play(game, players) {
    const [peer, other] = players;
    const bot = peer.bot;
    const floor = bot.entity.position.floored().offset(0, -1, 0);
    if (game === "TNT Run") {
        await until(() => bot.blockAt(floor)?.name === "air", "the tile under the runner to crumble");
    } else if (game === "Block Party") {
        await until(() => bot.inventory.items().some(item => item.name.endsWith("_wool")), "the first announced color");
    } else {
        await delay(4000);
        if (game === "Spleef") {
            assert.equal(bot.heldItem?.name, "diamond_shovel");
            const tile = floor.offset(0, 0, 1);
            assert.equal(bot.blockAt(tile)?.name, "snow_block");
            await bot.dig(bot.blockAt(tile));
            await until(() => other.bot.blockAt(tile)?.name === "air", "the opponent to see the missing snow");
        } else {
            assert.equal(bot.heldItem?.name, "fire_charge");
            const from = bot.entity.position.clone();
            bot.activateItem();
            await until(() => bot.entity.position.y > from.y + 0.5 && bot.entity.position.z > from.z + 0.5,
                "a blast to launch the racer");
            await until(() => bot.entity.onGround && Math.abs(bot.entity.position.z - 10.5) <= 2.5,
                "the racer to land on the next platform");
        }
    }
}

try {
    const unqueued = client("Direct" + stamp, arena);
    let denied = false;
    unqueued.on("kicked", reason => { denied = JSON.stringify(reason).includes("Minigames guide"); });
    await until(() => denied, "direct arena admission to be refused");

    const players = [player("Frost" + stamp), player("Snow" + stamp)];
    const first = players[0];
    await Promise.all(players.map(peer => signIn(peer, true)));
    await queue(first, "Spleef");
    first.bot.chat("/party home");
    await until(() => first.messages.some(line => line.includes("Use Exit Queue before leaving the hub")), "campus travel to be held");
    const exitSlot = first.bot.inventory.slots.slice(36, 45).findIndex(item => item?.name === "barrier");
    first.bot.setQuickBarSlot(exitSlot);
    await delay(250);
    first.bot.activateItem();
    await until(() => first.bot.inventory.items().some(item => item.name === "compass"), "hub inventory restoration");
    console.log("PASS direct admission, NPC menu, queue inventory, campus travel guard and Exit Queue");

    for (const game of ["Spleef", "TNT Jump", "TNT Run", "Block Party"]) {
        await Promise.all(players.map(peer => queue(peer, game)));
        await until(() => players.every(peer => peer.port === arena && peer.spawned
            && peer.bot.entity.position.y >= 90 && peer.bot.game?.gameMode !== "spectator"), game + " to start", 65000);
        await play(game, players);
        console.log("PASS server transfer and gameplay for " + game);
        first.bot.chat("/leave");
        await until(() => players.every(peer => peer.port === hub && peer.spawned), "both players to return from " + game);
        await Promise.all(players.map(peer => signIn(peer, false)));
        console.log("PASS both players returned to the hub after " + game);
    }
} finally {
    closed = true;
    for (const bot of clients) bot.quit();
}
