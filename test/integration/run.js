'use strict'
/*
 * Uçtan uca test: gerçek sunucu + 3 bot.
 * Ortam: MC_VERSION, SERVER_JAR, PLUGIN_JAR, DB=sqlite|mysql, WORK_DIR
 */
const fs = require('fs')
const path = require('path')
const { spawn, execFileSync } = require('child_process')
const mineflayer = require('mineflayer')

const VERSION = process.env.MC_VERSION
const DB = process.env.DB || 'sqlite'
const WORK = path.resolve(process.env.WORK_DIR || 'server')
const DATA = path.join(WORK, 'plugins', 'ItemLog')
const DBFILE = path.join(DATA, 'itemlog.db')
const PORT = 25599
const X = 200, Y = 100, Z = 200            // test platformu

const sleep = ms => new Promise(resolve => setTimeout(resolve, ms))
const results = []
let failed = 0
function check (name, ok, detail) {
  results.push(name)
  if (!ok) failed++
  console.log(`${ok ? '  ✔' : '  ✘ HATA'} ${name}${ok || detail === undefined ? '' : ' → ' + JSON.stringify(detail)}`)
}
async function until (name, fn, ms = 12000) {
  const end = Date.now() + ms
  let last
  while (Date.now() < end) {
    last = await fn()
    if (last) return last
    await sleep(200)
  }
  return last
}

// ── Veritabanı ───────────────────────────────────────────────────────────
function sqlRaw (sql) {
  if (DB === 'mysql') return execFileSync('mysql', ['-h127.0.0.1', '-uroot', '-proot', '-B', 'itemlog', '-e', sql], { encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore'] })
  return execFileSync('sqlite3', ['-cmd', '.timeout 5000', '-header', '-separator', '\t', '-nullvalue', 'NULL', DBFILE, sql], { encoding: 'utf8' })
}
function q (sql) {
  const lines = sqlRaw(sql).split('\n').filter(l => l.length)
  if (!lines.length) return []
  const head = lines[0].split('\t')
  return lines.slice(1).map(l => {
    const v = l.split('\t')
    return Object.fromEntries(head.map((h, i) => [h, v[i] === 'NULL' ? null : v[i]]))
  })
}
const COLS = 'id,event_type,player_name,related_name,item_material,item_amount,entity_uuid,linked_id'
const rows = (where) => q(`SELECT ${COLS} FROM item_logs WHERE ${where} ORDER BY id`)

/** ItemLog 1.0'ın oluşturduğu tablo + eski kayıtlar: güncelleme ve sayfalama testi. */
function seedOldDatabase () {
  const my = DB === 'mysql'
  let sql = `CREATE TABLE item_logs (id INTEGER PRIMARY KEY ${my ? 'AUTO_INCREMENT' : 'AUTOINCREMENT'},event_type VARCHAR(20) NOT NULL,player_uuid VARCHAR(36) NOT NULL,player_name VARCHAR(64) NOT NULL,related_uuid VARCHAR(36),related_name VARCHAR(64),item_material VARCHAR(64) NOT NULL,item_amount INTEGER NOT NULL,item_serialized MEDIUMTEXT,world VARCHAR(64) NOT NULL,loc_x DOUBLE NOT NULL,loc_y DOUBLE NOT NULL,loc_z DOUBLE NOT NULL,timestamp BIGINT NOT NULL,entity_uuid VARCHAR(36),linked_id INTEGER DEFAULT -1);`
  sql += 'CREATE INDEX idx_il_player ON item_logs(player_uuid);CREATE INDEX idx_il_related ON item_logs(related_uuid);CREATE INDEX idx_il_type ON item_logs(event_type);'
  const values = []
  for (let i = 0; i < 100; i++) {
    values.push(`('DROP','00000000-0000-3000-8000-000000000001','Eski',NULL,NULL,'ELYTRA',1,NULL,'world',1,2,3,${1700000000000 + i},NULL,-1)`)
  }
  sql += 'INSERT INTO item_logs(event_type,player_uuid,player_name,related_uuid,related_name,item_material,item_amount,item_serialized,world,loc_x,loc_y,loc_z,timestamp,entity_uuid,linked_id) VALUES ' + values.join(',') + ';'
  if (my) execFileSync('mysql', ['-h127.0.0.1', '-uroot', '-proot', '-e', 'DROP DATABASE IF EXISTS itemlog; CREATE DATABASE itemlog'], { stdio: ['ignore', 'pipe', 'ignore'] })
  sqlRaw(sql)
}

// ── Sunucu ───────────────────────────────────────────────────────────────
let server
let log = ''
function prepare () {
  fs.rmSync(WORK, { recursive: true, force: true })
  fs.mkdirSync(DATA, { recursive: true })
  fs.copyFileSync(process.env.PLUGIN_JAR, path.join(WORK, 'plugins', 'ItemLog.jar'))
  fs.writeFileSync(path.join(WORK, 'eula.txt'), 'eula=true\n')
  fs.writeFileSync(path.join(WORK, 'server.properties'), [
    'online-mode=false', `server-port=${PORT}`, 'level-type=flat', 'spawn-protection=0', 'spawn-monsters=false',
    'spawn-animals=false', 'spawn-npcs=false', 'generate-structures=false', 'difficulty=peaceful', 'gamemode=survival', 'view-distance=4',
    'allow-nether=false', 'enforce-secure-profile=false', 'sync-chunk-writes=false', 'max-players=5', ''].join('\n'))
  fs.writeFileSync(path.join(WORK, 'bukkit.yml'), 'settings:\n  allow-end: false\n  connection-throttle: -1\n')
  let cfg = fs.readFileSync(path.join(__dirname, '../../src/main/resources/config.yml'), 'utf8')
  if (DB === 'mysql') cfg = cfg.replace('type: sqlite', 'type: mysql').replace("password: ''", 'password: root')
  fs.writeFileSync(path.join(DATA, 'config.yml'), cfg)
  seedOldDatabase()
}
function start () {
  server = spawn('java', ['-Xmx2G', '-Dcom.mojang.eula.agree=true', '-Dfile.encoding=UTF-8', '-jar', path.resolve(process.env.SERVER_JAR), 'nogui'], { cwd: WORK })
  const onData = d => { log += d.toString('utf8') }
  server.stdout.on('data', onData)
  server.stderr.on('data', onData)
  server.exited = new Promise(resolve => server.on('exit', resolve))
}
const cmd = c => server.stdin.write(c + '\n')
/** Komut gönderir, sonrasında çıkan konsol metninde desen arar. */
async function cmdExpect (c, re, ms = 6000) {
  const from = log.length
  cmd(c)
  return until(c, () => log.slice(from).match(re), ms)
}

// ── Botlar ───────────────────────────────────────────────────────────────
function join (username) {
  return new Promise((resolve, reject) => {
    const bot = mineflayer.createBot({ host: '127.0.0.1', port: PORT, username, version: VERSION, auth: 'offline', viewDistance: 'tiny' })
    const t = setTimeout(() => reject(new Error(username + ' bağlanamadı')), 60000)
    bot.once('spawn', () => { clearTimeout(t); resolve(bot) })
    bot.on('error', e => console.log(`  [${username}] ${e.message}`))
    bot.on('kicked', r => { if (!stopping) console.log(`  [${username}] atıldı: ${JSON.stringify(r)}`) })
    bot.on('messagestr', m => { bot.lastMessages = (bot.lastMessages || '') + m + '\n' })
  })
}
let stopping = false
const inv = (bot, name) => bot.inventory.items().filter(i => i.name === name).reduce((a, i) => a + i.count, 0)
async function give (bot, item, count) {
  const before = inv(bot, item)
  cmd(`give ${bot.username} minecraft:${item} ${count}`)
  await until('give', () => inv(bot, item) >= before + count)
}
async function toss (bot, item) {
  const stack = bot.inventory.items().find(i => i.name === item)
  if (!stack) throw new Error(`${bot.username} envanterinde ${item} yok`)
  await bot.tossStack(stack)
}
const spread = async () => {
  cmd(`tp Ali ${X - 15} ${Y} ${Z}`); cmd(`tp Veli ${X} ${Y} ${Z}`); cmd(`tp Can ${X + 15} ${Y} ${Z}`)
  await sleep(700)
}
const clean = async () => {
  await spread()
  for (const n of ['Ali', 'Veli', 'Can']) cmd(`clear ${n}`)
  cmd('kill @e[type=item]')
  await sleep(700)
}
const toItem = async n => { cmd(`tp ${n} @e[type=item,limit=1]`); await sleep(900) }

function nextWindow (bot, ms = 8000) {
  return new Promise(resolve => {
    const t = setTimeout(() => { bot.removeListener('windowOpen', on); resolve(null) }, ms)
    const on = w => { clearTimeout(t); setTimeout(() => resolve(w), 350) }
    bot.once('windowOpen', on)
  })
}
async function openWith (bot, text) {
  const w = nextWindow(bot)
  bot.chat(text)
  return w
}
function rawClick (bot, slot, button = 0, mode = 0) {
  Promise.resolve(bot.clickWindow(slot, button, mode)).catch(() => {})
}
async function clickTo (bot, slot) {
  await sleep(250)
  const w = nextWindow(bot)
  rawClick(bot, slot)
  return w
}
const name = (w, slot) => (w && w.slots[slot] ? w.slots[slot].name : null)
const countRows = w => (w ? w.slots.slice(0, 45).filter(Boolean).length : -1)

// ── Senaryolar ───────────────────────────────────────────────────────────
async function scenarios () {
  start()
  const up = await until('start', () => /Done \(/.test(log) || server.exitCode !== null, 240000)
  if (!up || server.exitCode !== null) throw new Error('Sunucu açılmadı')
  check('Eklenti etkin', /ItemLog v[\d.]+ etkin/.test(log))
  check(`Veritabanı bağlı (${DB})`, new RegExp(DB === 'mysql' ? 'MySQL bağlandı' : 'SQLite bağlandı').test(log))
  const idx = DB === 'mysql' ? sqlRaw('SHOW INDEX FROM item_logs') : sqlRaw("SELECT name FROM sqlite_master WHERE type='index'")
  check('1.0 veritabanı güncellendi (yeni indexler var, eskiler yok)', /idx_il_player_ts/.test(idx) && !/idx_il_player\b/.test(idx) && !/idx_il_type/.test(idx))

  cmd(`forceload add ${X - 24} ${Z - 24} ${X + 24} ${Z + 24}`)
  await sleep(3000)
  cmd(`fill ${X - 24} ${Y - 1} ${Z - 24} ${X + 24} ${Y - 1} ${Z + 24} minecraft:stone`)
  const [ali, veli, can] = [await join('Ali'), await join('Veli'), await join('Can')]
  cmd('op Ali')
  await clean()
  await until('zemin', () => ali.entity.onGround)

  console.log('Atma → alma')
  await give(ali, 'netherite_sword', 1)
  await toss(ali, 'netherite_sword')
  const drop = await until('drop', () => rows("event_type='DROP' AND item_material='NETHERITE_SWORD'")[0])
  check('/give sahte atma kaydı üretmiyor', rows("item_material='NETHERITE_SWORD'").length === 1, rows("item_material='NETHERITE_SWORD'"))
  check('Atma kaydedildi', drop && drop.player_name === 'Ali' && drop.related_name === null, drop)
  await sleep(1500)
  cmd(`tp Ali ${X - 15} ${Y} ${Z + 15}`)
  await toItem('Veli')
  const pick = await until('pick', () => rows("event_type='PICKUP' AND item_material='NETHERITE_SWORD'")[0])
  const linked = rows("event_type='DROP' AND item_material='NETHERITE_SWORD'")[0]
  check('Alma, atana bağlandı', pick && pick.player_name === 'Veli' && pick.related_name === 'Ali' && linked.related_name === 'Veli' && linked.linked_id === pick.id && pick.linked_id === linked.id, { pick, linked })

  console.log('Kısmi alma (envanter dolu)')
  await clean()
  await give(veli, 'stone', 35 * 64)
  await give(veli, 'feather', 40)
  await give(ali, 'feather', 64)
  await toss(ali, 'feather')
  await sleep(1200)
  cmd(`tp Ali ${X - 15} ${Y} ${Z + 15}`)
  await toItem('Veli')
  await until('partial', () => rows("event_type='PICKUP' AND item_material='FEATHER'").length === 1)
  let f = rows("item_material='FEATHER'")
  check('Veli 24 tüy aldı, 40 yerde kaldı', f.length === 3 &&
    f.some(r => r.event_type === 'PICKUP' && r.player_name === 'Veli' && r.item_amount === '24' && r.related_name === 'Ali') &&
    f.some(r => r.event_type === 'DROP' && r.item_amount === '24' && r.related_name === 'Veli') &&
    f.some(r => r.event_type === 'DROP' && r.item_amount === '40' && r.related_name === null), f)
  cmd(`tp Veli ${X} ${Y} ${Z - 20}`)
  await sleep(500)
  await toItem('Can')
  await until('rest', () => rows("event_type='PICKUP' AND item_material='FEATHER'").length === 2)
  f = rows("item_material='FEATHER'")
  check('Kalan 40 tüy Can ile bağlandı', f.length === 4 &&
    f.some(r => r.event_type === 'PICKUP' && r.player_name === 'Can' && r.item_amount === '40' && r.related_name === 'Ali') &&
    f.filter(r => r.event_type === 'DROP').every(r => r.related_name !== null), f)

  console.log('Yerde birleşme (iki farklı atan)')
  await clean()
  await give(ali, 'golden_apple', 3)
  await give(can, 'golden_apple', 5)
  await toss(ali, 'golden_apple')
  await toss(can, 'golden_apple')
  await sleep(1500)
  let ticks = 0
  const merged = await until('merge', () => {
    if (ticks++ % 15 === 0) cmd(`tp @e[type=item] ${X} ${Y} ${Z + 15}`)
    const r = rows("event_type='DROP' AND item_material='GOLDEN_APPLE'")
    return r.length === 2 && r[0].entity_uuid === r[1].entity_uuid && r
  }, 15000)
  check('Birleşen itemler aynı yığına taşındı', merged, rows("item_material='GOLDEN_APPLE'"))
  await toItem('Veli')
  await until('mpick', () => rows("event_type='PICKUP' AND item_material='GOLDEN_APPLE'").length === 2)
  const ga = rows("event_type='PICKUP' AND item_material='GOLDEN_APPLE'")
  check('Her atan için ayrı alış kaydı', ga.length === 2 && ga.some(r => r.related_name === 'Ali' && r.item_amount === '3') && ga.some(r => r.related_name === 'Can' && r.item_amount === '5'), ga)

  console.log('Ölüm düşüşü')
  await clean()
  await give(veli, 'elytra', 1)
  await give(veli, 'totem_of_undying', 1)
  await give(veli, 'nether_star', 128)
  await give(veli, 'dirt', 10)
  cmd('kill Veli')
  const dd = await until('death', () => { const r = rows("event_type='DEATH_DROP'"); return r.length === 4 && r })
  check('Ölümde düşen 4 takipli yığın loglandı', dd, rows("event_type='DEATH_DROP'"))
  check('Hepsi yerdeki itemle eşleşti', dd && dd.every(r => r.entity_uuid && r.player_name === 'Veli'), dd)
  await sleep(1500)
  for (let i = 0; i < 12 && inv(ali, 'nether_star') + inv(ali, 'elytra') + inv(ali, 'totem_of_undying') < 130; i++) await toItem('Ali')
  await until('dpick', () => rows("event_type='DEATH_DROP' AND related_name IS NULL").length === 0)
  const dp = rows("event_type='DEATH_PICKUP'")
  check('Ölüden alma kayıtları bağlandı', rows("event_type='DEATH_DROP' AND related_name='Ali'").length === 4 &&
    dp.every(r => r.player_name === 'Ali' && r.related_name === 'Veli') && dp.reduce((a, r) => a + Number(r.item_amount), 0) === 130, { dp, dd: rows("event_type='DEATH_DROP'") })

  console.log('GUI')
  await clean()
  let w = await openWith(ali, '/itemlog veli')
  const expected = rows("player_name='Veli' OR related_name='Veli'").length
  check('Oyuncu logu açıldı, satır sayısı doğru', countRows(w) === expected && name(w, 49) === 'book', { rows: countRows(w), expected })
  rawClick(ali, 49); await sleep(300); rawClick(ali, 0, 0, 1); await sleep(100)
  w = await nextWindow(ali, 3000) || ali.currentWindow
  check('Detay açıldı', name(w, 31) === 'arrow' && name(w, 24) === 'nether_star', w && w.slots.map(s => s && s.name))
  w = await clickTo(ali, 22)
  check('Bağlı kayda geçildi', name(w, 31) === 'arrow' && name(w, 22) === 'tripwire_hook')
  w = await clickTo(ali, 31)
  check('Geri dönüldü', countRows(w) === expected)
  w = await clickTo(ali, 47)
  check('Filtre ekranı', name(w, 10) === 'gray_dye' && name(w, 22) === 'arrow')
  w = await clickTo(ali, 14)
  check('Filtre açıldı', name(w, 14) === 'red_dye')
  w = await clickTo(ali, 22)
  check('Filtre uygulandı', countRows(w) === 4, countRows(w))
  ali.closeWindow(ali.currentWindow)
  await sleep(500)
  check('GUI itemleri çalınamıyor', await cmdExpect('clear Ali minecraft:book 0', /No items were found|Found 0/i) && inv(ali, 'arrow') === 0 && inv(ali, 'hopper') === 0)

  w = await openWith(ali, '/itemlog Ali takas Veli')
  const trades = rows("event_type IN ('DROP','DEATH_DROP') AND ((player_name='Ali' AND related_name='Veli') OR (player_name='Veli' AND related_name='Ali'))").length
  check('Takas listesi doğru', trades === 7 && countRows(w) === trades, { trades, rows: countRows(w) })
  ali.closeWindow(ali.currentWindow)
  await sleep(400)

  w = await openWith(ali, '/itemlog eski')
  check('Sayfa 1 (eski veritabanı kayıtları)', countRows(w) === 45 && name(w, 53) === 'arrow', countRows(w))
  w = await clickTo(ali, 53)
  check('Sayfa 2', countRows(w) === 45 && name(w, 45) === 'arrow', countRows(w))
  w = await clickTo(ali, 53)
  check('Sayfa 3 (son)', countRows(w) === 10 && name(w, 53) !== 'arrow', countRows(w))
  ali.closeWindow(ali.currentWindow)
  await sleep(400)

  console.log('Kopya alma')
  w = await openWith(ali, '/itemlog Can')
  // Can'ın en yeni kaydı: Veli'ye giden 5 altın elma.
  await clickTo(ali, 0)
  await sleep(300)
  rawClick(ali, 24)
  await until('copy', () => log.includes('item kopyası aldı'), 5000)
  ali.closeWindow(ali.currentWindow)
  await sleep(600)
  check('Kopya doğru miktarda verildi', inv(ali, 'golden_apple') === 5, inv(ali, 'golden_apple'))

  console.log('Yetki, tab, reload')
  veli.lastMessages = ''
  veli.chat('/itemlog Ali')
  await sleep(1200)
  check('Yetkisiz oyuncu engellendi', !veli.currentWindow && /yetki|permission|unknown|bilinmeyen/i.test(veli.lastMessages || ''), veli.lastMessages)
  try {
    const tab = await Promise.race([ali.tabComplete('/itemlog es'), sleep(5000).then(() => null)])
    const list = (tab || []).map(m => (typeof m === 'string' ? m : m.match))
    check('Tab tamamlama', list.includes('Eski'), list)
  } catch (e) { check('Tab tamamlama', false, e.message) }

  const cfgFile = path.join(DATA, 'config.yml')
  const good = fs.readFileSync(cfgFile, 'utf8')
  fs.writeFileSync(cfgFile, good.replace('settings:', 'settings:\n\t bozuk: ['))
  check('Bozuk config reddedildi', await cmdExpect('itemlog reload', /eski ayarlar/))
  fs.writeFileSync(cfgFile, good.replace('retention-days: 0', 'retention-days: 30'))
  check('Reload çalışıyor', await cmdExpect('itemlogreload', /yeniden y/))
  check('Eski kayıtlar temizlendi (retention)', await until('purge', () => rows("player_name='Eski'").length === 0) && rows("player_name='Ali'").length > 0)

  if (DB === 'mysql') {
    console.log('MySQL kesintisi')
    await clean()
    await give(ali, 'heart_of_the_sea', 1)
    execFileSync('sudo', ['systemctl', 'stop', 'mysql'])
    await toss(ali, 'heart_of_the_sea')
    await sleep(4000)
    execFileSync('sudo', ['systemctl', 'start', 'mysql'])
    const r = await until('recover', () => { try { return rows("item_material='HEART_OF_THE_SEA'")[0] } catch (e) { return null } }, 60000)
    check('Kesinti sırasındaki log kaybolmadı', r && r.player_name === 'Ali', r)
  }

  console.log('Kapanış')
  await clean()
  await give(ali, 'trident', 1)
  await toss(ali, 'trident')
  stopping = true
  cmd('stop')
  await Promise.race([server.exited, sleep(60000)])
  check('Sunucu düzgün kapandı', server.exitCode === 0, server.exitCode)
  check('Kapanıştan hemen önceki log yazıldı', rows("event_type='DROP' AND item_material='TRIDENT'").length === 1)
  const bad = log.split('\n').filter(l => /at com\.jestron|Could not (pass event|load '?.*ItemLog)|generated an exception|Kayıt yazılamadı|beklenmeyen hata|IllegalPluginAccess/i.test(l))
  check('Konsolda eklenti hatası yok', bad.length === 0, bad.slice(0, 10))
}

prepare()
scenarios().catch(e => { failed++; console.log('  ✘ HATA', e.stack) }).finally(() => {
  if (server && server.exitCode === null) server.kill('SIGKILL')
  console.log(`\n${results.length} kontrol, ${failed} hata`)
  if (failed) console.log('── Sunucu konsolu (son 150 satır) ──\n' + log.split('\n').slice(-150).join('\n'))
  process.exit(failed ? 1 : 0)
})
