// Local practice partner: start this after the hub, then queue for a multiplayer game as usual.
const { mkdirSync, readFileSync, writeFileSync } = require('node:fs')
const { randomBytes } = require('node:crypto')
const { setTimeout: wait } = require('node:timers/promises')
const path = require('node:path')
const root = path.join(__dirname, '..')
const mineflayer = require(process.env.HILL175_SMOKE_BOT_ROOT ?? path.join(root, 'runtime/smoke-bot/mineflayer'))
const host = '127.0.0.1'
const port = Number(process.env.HILL175_SMOKE_HUB_PORT ?? 25961)
const name = 'HillSmoke'
const credentialDirectory = path.join(root, 'runtime/minigame-smoke')
const credential = path.join(credentialDirectory, `${name}-${port}.password`)
mkdirSync(credentialDirectory, {recursive: true})
let password
try { password = readFileSync(credential, 'utf8').trim() }
catch (error) {
  if (error.code !== 'ENOENT') throw error
  password = randomBytes(18).toString('hex')
  writeFileSync(credential, password, {flag: 'wx', mode: 0o600})
}

const hub = 'minecraft:hill_hub'
const arenas = new Map([
  ['minecraft:hill175_quad_run', 'TNT Run'],
  ['minecraft:hill175_quad_jump', 'TNT Jump'],
  ['minecraft:hill175_quad_spleef', 'Spleef'],
  ['minecraft:hill175_quad_party', 'Block Party'],
  ['minecraft:hill175_campus_grand_prix', 'F1 Boat Racing']
])
const games = new Set(arenas.values())
const log = text => console.log(new Date().toISOString(), text)
let active

// 26.2 item text and inventory titles are NBT chat components, sometimes split across styled children.
function componentText(value) {
  if (typeof value === 'string') return value.replace(/§./g, '')
  if (Array.isArray(value)) return value.map(componentText).join('')
  if (!value || typeof value !== 'object') return ''
  if (value.type === 'list') return componentText(value.value.value)
  if (value.type === 'string' || value.type === 'compound') return componentText(value.value)
  return componentText(value.text) + componentText(value.extra)
}
const isMenu = window => window && componentText(window.title).trim() === 'Minigames'
const lore = item => (item.customLore ?? []).map(componentText).join('\n')

async function followQueue(peer) {
  const {bot} = peer
  const inHub = () => active === peer && peer.world === hub
  let ready = false, aloneSince = 0, previousQueue
  while (active === peer) {
    await wait(1500)
    if (!inHub()) {
      previousQueue = undefined
      const game = arenas.get(peer.world)
      const waiting = game && game !== 'F1 Boat Racing' && !peer.round.started
      const hasPartner = waiting && Object.values(bot.entities).some(entity =>
        entity.type === 'player' && entity.id !== bot.entity?.id)
      if (waiting && !hasPartner) {
        peer.round.aloneSince ??= Date.now()
        if (Date.now() - peer.round.aloneSince >= 8000) {
          bot.chat('/leave')
          peer.round.aloneSince = Date.now()
        }
      } else delete peer.round.aloneSince
      aloneSince = 0
      continue
    }
    try {
      if (bot.currentWindow) {
        if (!isMenu(bot.currentWindow)) continue
        bot.closeWindow(bot.currentWindow)
      }
      peer.menu = undefined
      bot.chat('/play')
      for (let retry = 0; retry < 15 && inHub() && !peer.menu; retry++) await wait(80)
      const window = peer.menu
      if (!inHub() || !window || bot.currentWindow !== window) continue
      const choices = window.slots.slice(0, window.inventoryStart).flatMap((item, slot) => {
        if (!item) return []
        const title = componentText(item.customName).trim()
        if (!games.has(title)) return [] // Parkour is solo.
        const count = /\b(\d+)\s+in queue\b/.exec(lore(item))
        return [{title, slot, count: count ? Number(count[1]) : undefined}]
      })
      if (!ready && choices.length === games.size) {
        log('Ready in hub, watching all five multiplayer queues.')
        ready = true
      }
      const ticket = bot.inventory.items().find(item => item.name === 'red_dye' &&
        componentText(item.customName).trim() === 'Leave Queue')
      const queued = ticket && choices.find(({title}) => lore(ticket).includes(`leave the ${title} queue`))
      const choice = choices.find(candidate => candidate !== queued && candidate.count > 0)
      if (choice && !(queued?.count > 1)) {
        aloneSince = 0
        log(`Joining ${choice.title} (${choice.count} waiting).`)
        await bot.clickWindow(choice.slot, 0, 0) // The server closes this menu on selection.
        continue
      }
      bot.closeWindow(window)
      if (queued?.title !== previousQueue) aloneSince = 0
      previousQueue = queued?.title
      // Don't strand the partner if the human leaves. This is hub-only and requires the current queue ticket.
      if (queued?.count === 1) {
        aloneSince ||= Date.now()
        if (Date.now() - aloneSince >= 4500) {
          bot.chat('/leave')
          aloneSince = 0
        }
      } else aloneSince = 0
    } catch (error) {
      if (inHub()) log('Menu retry: ' + error.message)
    }
  }
}

const tntFloor = new Set(['sand', 'red_sand', 'gravel', 'suspicious_sand', 'suspicious_gravel'])
const goldPad = 'light_weighted_pressure_plate'
const directions = [[1, 0], [1, 1], [0, 1], [-1, 1], [-1, 0], [-1, -1], [0, -1], [1, -1]]
const horizontalDistance = (a, b) => Math.hypot(a.x - b.x, a.z - b.z)

function clearPath(bot, from, target, floor) {
  const delta = target.minus(from)
  const steps = Math.ceil(horizontalDistance(from, target) * 2)
  for (let step = 1; step <= steps; step++) {
    const point = from.plus(delta.scaled(step / steps))
    if (!floor(bot.blockAt(point.offset(0, -0.2, 0))?.name)) return false
    const obstacle = bot.blockAt(point)
    if (obstacle?.boundingBox !== 'empty' && obstacle?.name !== goldPad) return false
  }
  return true
}

function nextWaypoint(bot, from, floor, round, seekPads) {
  if (round.target && horizontalDistance(from, round.target) > 0.7 &&
      clearPath(bot, from, round.target, floor)) return round.target
  let best, bestScore = -Infinity
  const base = from.floored()
  for (let turn = 0; turn < directions.length; turn++) {
    const heading = (round.heading + turn) % directions.length
    const [dx, dz] = directions[heading]
    for (let length = 2; length <= 5; length++) {
      const point = from.clone().set(base.x + 0.5 + dx * length, from.y, base.z + 0.5 + dz * length)
      if (!clearPath(bot, from, point, floor)) break
      const pad = seekPads && bot.blockAt(point)?.name === goldPad
      const score = length - Math.min(turn, directions.length - turn) + (pad ? 5 : 0)
      if (score > bestScore) {
        bestScore = score
        best = {point, heading}
      }
    }
  }
  if (best) round.heading = best.heading
  round.target = best?.point
  return round.target
}

function startRound(peer) {
  const game = arenas.get(peer.world)
  if (!game || peer.round.started) return
  peer.round.started = true
  log(`Playing ${game}`)
}

async function play(peer) {
  const {bot} = peer
  while (active === peer) {
    await wait(100)
    if (active !== peer) return
    const {world, round} = peer
    const game = arenas.get(world)
    if (!game || !bot.entity || !round.started || bot.game.gameMode === 'spectator' || bot.vehicle ||
        game === 'F1 Boat Racing' || !bot.entity.onGround) {
      bot.clearControlStates()
      continue
    }
    const pos = bot.entity.position.clone()
    let target
    if (game === 'Block Party') {
      const color = bot.inventory.items().find(item => item.name.endsWith('_wool'))
      const floorY = Math.floor(pos.y - 0.2)
      if (color) {
        const type = bot.registry.blocksByName[color.name]?.id
        const tile = type != null && bot.findBlock({matching: type, maxDistance: 18,
          useExtraInfo: block => block.position.y === floorY})
        if (tile) target = tile.position.offset(0.5, 1, 0.5)
      }
    } else {
      const spleef = game === 'Spleef'
      const floor = block => spleef ? block === 'snow_block' : tntFloor.has(block)
      if (floor(bot.blockAt(pos.offset(0, -0.2, 0))?.name)) {
        if (spleef && Date.now() >= round.nextDig) {
          const shovel = bot.inventory.slots.slice(36, 45).findIndex(item => item?.name.endsWith('_shovel'))
          const opponent = bot.nearestEntity(entity => entity.type === 'player' && entity.username !== name)
          if (shovel >= 0 && opponent && Math.abs(opponent.position.y - pos.y) < 0.5) {
            const tile = bot.blockAt(opponent.position.offset(0, -0.2, 0))
            const distance = tile && horizontalDistance(pos, tile.position.offset(0.5, 1, 0.5))
            if (tile?.name === 'snow_block' && distance > 1.3 && distance < 3.2 && bot.canDigBlock(tile)) {
              bot.clearControlStates()
              bot.setQuickBarSlot(shovel)
              round.nextDig = Date.now() + 1800
              await bot.dig(tile, true).catch(() => {})
              continue
            }
          }
        }
        target = nextWaypoint(bot, pos, floor, round, game === 'TNT Jump')
      }
    }
    const moving = target && horizontalDistance(pos, target) > 0.45
    if (moving) {
      await bot.lookAt(target.offset(0, bot.entity.eyeHeight, 0), true)
      if (active !== peer || peer.round !== round) continue
    }
    bot.setControlState('sprint', Boolean(moving && game !== 'Spleef'))
    bot.setControlState('forward', Boolean(moving))
  }
}

function connect() {
  const bot = mineflayer.createBot({host, port, username: name, auth: 'offline', version: '26.2', plugins: {team: false}})
  const peer = {bot, round: {}}
  active = peer
  const client = bot._client
  for (const packetName of ['login', 'respawn']) {
    client.on(packetName, packet => {
      const world = packet.worldState.name
      if (peer.world === world) return
      if (world === hub && arenas.has(peer.world)) log('Returned to the hub on the same connection.')
      peer.world = world
      peer.round = {started: false, heading: 0, nextDig: 0}
      bot.clearControlStates()
    })
  }
  bot.on('windowOpen', window => { if (isMenu(window)) peer.menu = window })
  client.on('entity_velocity', packet => {
    const entity = bot.entity
    if (entity?.id === packet.entityId) {
      // The local fork scales modern lpVec3 velocity as if it were a legacy short.
      queueMicrotask(() => entity.velocity.set(packet.velocity.x, packet.velocity.y, packet.velocity.z))
    }
  })
  client.on('transfer', () => {
    bot.clearControlStates()
    log('Unexpected transfer packet received.')
  })
  bot.on('mount', () => {
    if (arenas.get(peer.world) !== 'F1 Boat Racing') return
    startRound(peer)
    // moveVehicle() in the local fork only sends input; it has no client-side boat movement simulation.
    // Let the server seat us and stay aboard at the grid through the human's finish and the race grace period.
    log('F1 grid partner: staying aboard until the server ends the race.')
  })
  for (const packetName of ['set_title_text', 'set_title_subtitle']) {
    client.on(packetName, packet => {
      if (/^(go!|the game has started)[.!]?$/i.test(componentText(packet.text).trim())) startRound(peer)
    })
  }
  let authSent = false
  bot.on('messagestr', line => {
    if (/\bArena started\.|Block Party starts with/.test(line)) startRound(peer)
    if (/^You (joined|left) the .+ queue\.|wins the Hill Grand Prix|Hill Grand Prix has ended/.test(line)) log(line)
    if (authSent) return
    const register = line.includes('/register <password>')
    if (register || line.includes('/login <password>')) {
      authSent = true
      setTimeout(() => {
        if (active === peer) bot.chat(register ? '/register ' + password + ' ' + password : '/login ' + password)
      }, 750)
    }
  })
  bot.on('end', () => {
    if (active !== peer) return
    active = null
    setTimeout(connect, 4000)
  })
  bot.on('error', error => log('Client: ' + error.message))
  bot.on('kicked', reason => log('Disconnected: ' + JSON.stringify(reason).slice(0, 150)))
  bot.once('spawn', () => {
    Promise.all([followQueue(peer), play(peer)]).catch(error => {
      log(error.message)
      if (active === peer) bot.quit()
    })
  })
}
connect()
