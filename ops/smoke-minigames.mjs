// Smoke test for the hub minigame flow against a local Paper server running the published game plugins.
// Checks: offline sign-in, the HillMinigames NPC menu (title and "<N> playing" lore), hub queueing (chat, Leave Queue
// dye, /leave), dispatch of two queued players into an arena world, Parkour's solo join, and the return to the hub
// with the hub compass when a round ends or on /leave.
// Run the whole suite:  HILL175_SMOKE_HUB_PORT=25961 node ops/smoke-minigames.mjs
// Run one case:         node ops/smoke-minigames.mjs "<Game Title>" <bots> <play|leave|queue-leave>
// Mineflayer is loaded from HILL175_SMOKE_BOT_ROOT, default runtime/smoke-bot/mineflayer. Exits non-zero on failure.
import assert from "node:assert/strict";
import { createRequire } from "node:module";
import path from "node:path";
import { setTimeout as delay } from "node:timers/promises";
import { fileURLToPath } from "node:url";

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const mineflayer = createRequire(import.meta.url)(process.env.HILL175_SMOKE_BOT_ROOT ?? path.join(root, "runtime/smoke-bot/mineflayer"));
const port = Number(process.env.HILL175_SMOKE_HUB_PORT ?? 25961);
const hub = "minecraft:hill_hub";
const modes = ["play", "leave", "queue-leave"];
const suite = [["TNT Run", 1, "queue-leave"], ["TNT Run", 2, "play"], ["TNT Jump", 2, "play"],
    ["Spleef", 2, "play"], ["Block Party", 2, "play"], ["Parkour", 1, "leave"]];
const roundTimeout = 600000;
const stamp = Date.now().toString().slice(-6);
const password = "Snow" + stamp + "!";
const log = (...args) => console.log(new Date().toISOString().slice(11, 19), ...args);
let peers = [];

async function until(test, label, timeout = 60000) {
    const deadline = Date.now() + timeout;
    while (true) {
        for (const peer of peers) if (peer.failure) throw peer.failure;
        if (test()) return;
        if (Date.now() >= deadline) {
            const state = peers.map(({name, world, bot}) => [name, world, bot.entity?.position?.floored(), bot.game?.gameMode].join(" "));
            throw new Error("Timed out waiting for " + label + ". " + state.join(" | "));
        }
        await delay(100);
    }
}

function text(tag) {
    if (tag == null) return "";
    if (typeof tag === "string") return tag;
    if (tag.type === "string") return tag.value;
    if (tag.type !== "compound") return "";
    const {text: head, extra} = tag.value;
    return text(head) + (extra?.value?.value ?? []).map(value => text({type: extra.value.type, value})).join("");
}

function connect(name) {
    const bot = mineflayer.createBot({host: "127.0.0.1", port, username: name, auth: "offline", version: "26.2", plugins: {team: false}});
    const peer = {name, bot, messages: [], worlds: []};
    const fail = reason => { if (!peer.closing) peer.failure ??= new Error(name + " " + reason); };
    const enter = packet => { peer.world = packet.worldState.name; peer.worlds.push(peer.world); };
    peers.push(peer);
    bot._client.on("login", enter);
    bot._client.on("respawn", enter);
    // The pinned Mineflayer fork divides modern lpVec3 velocities by 8000.
    bot._client.on("entity_velocity", ({entityId, velocity: {x, y, z}}) => {
        if (bot.entity?.id === entityId) queueMicrotask(() => bot.entity.velocity.set(x, y, z));
    });
    bot.once("spawn", () => { peer.spawned = true; });
    bot.on("messagestr", line => { peer.messages.push(line); if (line.trim()) log(name, "chat", line); });
    bot.on("kicked", reason => fail("was kicked: " + JSON.stringify(reason)));
    bot.on("end", reason => fail("disconnected: " + reason));
    bot.on("error", error => fail(error.message));
    return peer;
}

const hasItem = (bot, name) => bot.inventory.items().some(item => item.name === name);
const guide = bot => Object.values(bot.entities).find(entity => entity.username === "HillMinigames");
const inHub = peer => peer.world === hub && hasItem(peer.bot, "compass");
const heard = (peer, line) => peer.messages.some(message => message.includes(line));
const authPrompt = peer => peer.messages.find(line => /\/(register|login) <password>/.test(line));

async function signIn(peer) {
    await until(() => peer.spawned, peer.name + " spawn");
    await until(() => authPrompt(peer), peer.name + " sign-in prompt");
    peer.bot.chat(authPrompt(peer).includes("/register") ? `/register ${password} ${password}` : "/login " + password);
    await until(() => inHub(peer) && guide(peer.bot), peer.name + " in the hub with the HillMinigames NPC");
    await delay(1500);
}

async function openMenu(peer) {
    const {bot} = peer;
    const npc = guide(bot);
    await bot.lookAt(npc.position.offset(0, 1.4, 0), true);
    bot._client.write("use_entity", {target: npc.id, hand: 0, location: {x: 0, y: 1, z: 0}, usingSecondaryAction: false});
    await until(() => bot.currentWindow, peer.name + " HillMinigames menu", 10000);
    const {slots, inventoryStart} = bot.currentWindow;
    return slots.slice(0, inventoryStart).flatMap((item, slot) => item ? [{
        slot,
        title: text(item.customName),
        lore: (item.customLore ?? []).map(text).join("\n")
    }] : []);
}

async function pick(peer, game) {
    const entries = await openMenu(peer);
    const entry = entries.find(({title}) => title.includes(game));
    assert.ok(entry, `${game} is in the menu: ${entries.map(({title}) => title.trim()).filter(Boolean).join(", ")}`);
    const expected = game === "Parkour" ? /^\d+ playing$/m : /^\d+ playing · \d+ in queue$/m;
    assert.match(entry.lore, expected, `${game} menu lore`);
    log(peer.name, "menu", game, JSON.stringify(entry.lore.split("\n").pop()));
    await peer.bot.clickWindow(entry.slot, 0, 0);
}

async function queueLeave(peer, game) {
    await pick(peer, game);
    await until(() => hasItem(peer.bot, "red_dye") && peer.world === hub, peer.name + " queued in the hub with the Leave Queue dye", 10000);
    const dye = peer.bot.inventory.slots[40];
    assert.ok(dye?.name === "red_dye" && text(dye.customName) === "Leave Queue", "Leave Queue dye is in hotbar slot 4");
    await until(() => heard(peer, `You joined the ${game} queue.`), peer.name + " queue chat", 5000);
    await until(() => heard(peer, `joined the ${game} queue (1/2)`), peer.name + " queue broadcast", 5000);
    peer.bot.chat("/leave");
    await until(() => !hasItem(peer.bot, "red_dye") && inHub(peer), peer.name + " out of the queue", 10000);
    await until(() => heard(peer, `You left the ${game} queue.`), peer.name + " leave chat", 5000);
}

async function digDown(peer) {
    const {bot} = peer;
    await delay(1000);
    while (!peer.closing && peer.world !== hub) {
        const below = bot.blockAt(bot.entity.position.offset(0, -0.5, 0));
        if (below && below.name !== "air" && bot.canDigBlock(below)) await bot.dig(below, true).catch(() => delay(300));
        else await delay(250);
    }
}

async function enterGame(game) {
    for (const [index, peer] of peers.entries()) {
        await pick(peer, game);
        if (index === 0 && peers.length > 1) {
            await until(() => hasItem(peer.bot, "red_dye") || peer.world !== hub, peer.name + " queued or sent in", 10000);
            log(peer.name, peer.world === hub ? "waiting in the hub queue" : "joined a forming round");
        }
        await delay(800);
    }
    await until(() => peers.every(peer => peer.world !== hub), "everyone to leave the hub for " + game, 15000);
    log("in game", peers.map(({name, world, bot}) => `${name}@${world} ${bot.entity.position.floored()}`).join(", "));
}

async function playRound(game, mode) {
    await enterGame(game);
    if (mode === "leave") peers.forEach(peer => peer.bot.chat("/leave"));
    else if (game === "Spleef") digDown(peers[0]);
    await until(() => peers.every(inHub), "everyone back in the hub", mode === "leave" ? 20000 : roundTimeout);
    await delay(1500);
    for (const {name, bot, worlds} of peers) {
        log(name, "hub inventory", bot.inventory.items().map(item => item.name + "@" + item.slot).join(" "), "|", worlds.join(" > "));
        assert.ok(!hasItem(bot, "red_dye"), name + " has no leftover Leave Queue dye");
    }
}

async function runCase(caseNumber, game, count, mode) {
    assert.ok(modes.includes(mode), `mode must be one of ${modes.join(", ")}`);
    peers = [];
    try {
        for (let i = 0; i < count; i++) {
            connect(`Smk${stamp}${caseNumber}${String.fromCharCode(65 + i)}`);
            await delay(600);
        }
        for (const peer of peers) await signIn(peer);
        log("signed in", peers.map(({name}) => name).join(", "));
        if (mode === "queue-leave") await queueLeave(peers[0], game);
        else await playRound(game, mode);
    } finally {
        for (const peer of peers) { peer.closing = true; peer.bot.quit(); }
        await delay(500);
    }
    log(`PASS ${game} x${count} ${mode}`);
}

const [game, count = "2", mode = "play"] = process.argv.slice(2);
const cases = game ? [[game, Number(count), mode]] : suite;
let exitCode = 0;
try {
    for (const [index, args] of cases.entries()) await runCase(index, ...args).catch(error => {
        error.message = `${args[0]} x${args[1]} ${args[2]}: ${error.message}`;
        throw error;
    });
    log(`PASS ${cases.length} case(s)`);
} catch (error) {
    console.error("FAIL " + error.message);
    exitCode = 1;
}
process.exit(exitCode);
