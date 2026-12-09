const { mkdirSync, readFileSync, writeFileSync } = require('node:fs')
const { randomBytes } = require('node:crypto')
const { setTimeout: wait } = require('node:timers/promises')
const path = require('node:path')
const root = path.join(__dirname, '..')
const mineflayer = require(process.env.HILL175_SMOKE_BOT_ROOT ?? path.join(root, 'runtime/smoke-bot/mineflayer'))
const host = '127.0.0.1'
const port = Number(process.env.HILL175_SMOKE_HUB_PORT ?? 25961)
const name = 'HillTestBot'
const credentialDirectory = path.join(root, 'runtime/minigame-smoke')
const credential = path.join(credentialDirectory, 'partner.password')
mkdirSync(credentialDirectory, {recursive: true})
let password
try { password = readFileSync(credential, 'utf8').trim() }
catch (error) {
  if (error.code !== 'ENOENT') throw error
  password = randomBytes(18).toString('hex')
  writeFileSync(credential, password, {flag: 'wx', mode: 0o600})
}
const games = ['Spleef', 'TNT Jump', 'TNT Run', 'Block Party', 'Parkour']
const log = text => console.log(new Date().toISOString(), text)
let game, active, currentWorld, started = false

async function followQueue(bot) {
  let menuChecked = false
  while (active === bot) {
    await wait(1500)
    if (active !== bot) break
    const guide = Object.values(bot.entities).find(entity => entity.username === 'HillMinigames')
    const humanPresent = Object.values(bot.players).some(player => player.username !== name && player.listed)
    if (!guide || !bot.entity || (!humanPresent && menuChecked)) continue
    if (!bot.inventory.items().some(item => item.name === 'compass')) continue
    if (bot.entity.position.distanceTo(guide.position) > 3.8) continue
    try {
      if (bot.currentWindow) bot.closeWindow(bot.currentWindow)
      await bot.lookAt(guide.position.offset(0,1.2,0), true)
      bot._client.write('use_entity', {target:guide.id,hand:0,location:{x:0,y:1,z:0},usingSecondaryAction:false})
      for(let i=0; i<12 && !bot.currentWindow && active===bot; i++) await wait(80)
      const window = bot.currentWindow
      if (!window || active !== bot) continue
      const slots = window.slots.slice(0,window.inventoryStart)
      const choices = slots.map((item, slot) => {
        if (!item) return null
        const title = games.find(g => JSON.stringify(item.customName ?? '').includes(g))
        const count = /(\d+)\s*\/\s*8 queued/.exec(JSON.stringify(item.customLore))
        return title && count ? {title,slot,count:Number(count[1])} : null
      }).filter(Boolean)
      if (!menuChecked && choices.length === games.length) {
        log('Ready in hub, watching all five queues.')
        menuChecked=true
      }
      const choice = choices.find(c => c.count===1)
      if (choice) {
        started = false
        game = choice.title
        await bot.clickWindow(choice.slot,0,0)
      } else bot.closeWindow(window)
    } catch(error) { if (active === bot) log('Menu retry: '+error.message) }
  }
}

async function play(bot) {
  let corner = 0, nextAction = 0
  const route = [[5,5],[-5,5],[-5,-5],[5,-5]]
  while (active === bot) {
    await wait(120)
    if (active !== bot || !bot.entity) return
    const pos = bot.entity.position
    if (currentWorld !== 'minecraft:hill175_arenas') {
      if (started && currentWorld === 'minecraft:hill_hub') log('Returned to the hub on the same connection.')
      started = false
      corner = 0
      nextAction = 0
      bot.clearControlStates()
      continue
    }
    if (game && game !== 'Block Party') started = true
    if (!started || bot.game.gameMode === 'spectator' || pos.y < 79) {
      bot.clearControlStates()
      continue
    }
    let target
    if (game === 'TNT Jump') {
      const tnt = bot.registry.blocksByName.tnt.id
      const tile = bot.findBlock({matching: tnt, maxDistance: 6, useExtraInfo: block =>
        block.position.y === 96 && block.position.z + 0.5 > pos.z + 1 &&
        Math.abs(block.position.x + 0.5 - pos.x) < 1.3})
      if (tile) {
        target = tile.position.offset(0.5, 1, 0.5)
        if (bot.entity.onGround && bot.heldItem?.name === 'stone_pressure_plate' &&
            bot.blockAt(tile.position.offset(0, 1, 0))?.name === 'air' &&
            pos.distanceTo(target) < 4.1 && Date.now() >= nextAction) {
          await bot._genericPlace(tile, tile.position.offset(0, 1, 0).minus(tile.position), {forceLook: true})
            .catch(error => log('Plate placement retry: ' + error.message))
          nextAction = Date.now() + 300
        }
        bot.setControlState('jump', bot.entity.onGround && pos.distanceTo(target) > 1)
      } else bot.clearControlStates()
    } else if (game === 'Parkour') {
      const floor = pos.floored().offset(0, -1, 0)
      target = pos.clone().set(638.5, pos.y, pos.z - 2)
      const gap = bot.blockAt(floor.offset(0, 0, -1))?.name === 'air'
      const nearEdge = pos.z - Math.floor(pos.z) < 0.55
      bot.setControlState('sprint', gap && bot.blockAt(floor.offset(0, 0, -2))?.name === 'air')
      bot.setControlState('jump', bot.entity.onGround && gap && nearEdge)
    } else if (game === 'Block Party') {
      const color = bot.inventory.items().find(item => item.name.endsWith('_wool'))
      if (!color) {
        bot.clearControlStates()
        continue
      }
      const blockType = bot.registry.blocksByName[color.name]
      const tile=blockType && bot.findBlock({matching:blockType.id,maxDistance:24,
        useExtraInfo:b=>b.position?.y===96})
      if (tile) target=tile.position.offset(0.5,1,0.5)
    } else if (game==='TNT Run' || game==='Spleef') {
      const center=game==='TNT Run'?320:0
      let [x,z]=route[corner]
      if(Math.hypot(center+x-pos.x,z-pos.z)<1.5) { corner=(corner+1)%route.length; [x,z]=route[corner] }
      target=pos.clone().set(center+x+0.5,pos.y,z+0.5)
      const shovel = bot.inventory.slots.slice(36, 45).findIndex(item => item?.name === 'stone_shovel')
      if (game === 'Spleef' && shovel >= 0 && bot.heldItem?.name !== 'stone_shovel') bot.setQuickBarSlot(shovel)
      if (game === 'Spleef' && Date.now() > nextAction && bot.heldItem?.name === 'stone_shovel') {
        const other=bot.nearestEntity(e=>e.type==='player' && e.username!==name)
        if(other && other.position.distanceTo(pos)<3.5) {
          const tile=bot.blockAt(other.position.floored().offset(0,-1,0))
          if(tile?.name==='snow_block' && pos.distanceTo(tile.position.offset(0.5,1,0.5))>1.1) {
            await bot.dig(tile).catch(()=>{})
            nextAction=Date.now()+1700
          }
        }
      }
    }
    if (target && Math.hypot(target.x-pos.x,target.z-pos.z)>.7) {
      await bot.lookAt(target.offset(0,1.4,0),true)
      bot.setControlState('forward',true)
    } else bot.setControlState('forward',false)
  }
}

function connect() {
  const bot = mineflayer.createBot({host, port, username: name, auth: 'offline', version: '26.2', plugins: {team: false}})
  active = bot
  currentWorld = undefined
  game = undefined
  started = false
  const client = bot._client
  for (const packetName of ['login', 'respawn']) {
    client.on(packetName, packet => { currentWorld = packet.worldState.name })
  }
  let authSent = false, aloneSince = 0
  client.on('entity_velocity', packet => {
    if (bot.entity?.id === packet.entityId) {
      queueMicrotask(() => bot.entity.velocity.set(packet.velocity.x, packet.velocity.y, packet.velocity.z))
    }
  })
  client.on('transfer', () => {
    bot.clearControlStates()
    log('Unexpected transfer packet received.')
  })
  client.on('set_title_text', packet => {
    if (game && JSON.stringify(packet.text).includes('"Go!"')) {
      started = true
      log('Playing ' + game)
    }
  })
  bot.on('entityGone', entity => {
    if (!started || game !== 'Parkour' || entity.type !== 'player' || entity.username === name) return
    if (entity.position.distanceTo(bot.entity.position) > 12) return
    setTimeout(() => {
      if (active === bot && started && game === 'Parkour') {
        const nearbyHuman = bot.nearestEntity(candidate => candidate.type === 'player' &&
          candidate.username !== name && candidate.position.distanceTo(bot.entity.position) < 12)
        if (!nearbyHuman) bot.chat('/leave')
      }
    }, 750)
  })
  client.on('action_bar', packet => {
    const value = packet.text.value
    const message = typeof value === 'string' ? value : value.text?.value ?? ''
    if (!bot.inventory.items().some(item => item.name === 'barrier')) return
    if (/1\s*\/\s*8 queued/.test(message)) {
      aloneSince ||= Date.now()
      if (Date.now() - aloneSince > 2200) {
        bot.activateItem()
        aloneSince = 0
      }
    } else aloneSince = 0
  })
  bot.on('messagestr', line => {
    if (game === 'Block Party' && line.includes('Block Party starts with')) started = true
    if (line.startsWith('You joined the ') || line.startsWith('You left the ')) log(line)
    if (authSent) return
    const register = line.includes('/register <password>')
    if (register || line.includes('/login <password>')) {
      authSent = true
      setTimeout(() => {
        if (active === bot) bot.chat(register ? '/register ' + password + ' ' + password : '/login ' + password)
      }, 750)
    }
  })
  bot.on('end', () => {
    if (active !== bot) return
    active = null
    setTimeout(connect, 4000)
  })
  bot.on('error', error => log('Client: ' + error.message))
  bot.on('kicked', reason => log('Disconnected: ' + JSON.stringify(reason).slice(0, 150)))
  bot.once('spawn', () => {
    Promise.all([followQueue(bot), play(bot)]).catch(error => {
      log(error.message)
      if (active === bot) bot.quit()
    })
  })
}
connect()
