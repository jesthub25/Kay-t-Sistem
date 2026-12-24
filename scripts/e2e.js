'use strict';
/*
 * KayitPlugin uctan uca test.
 * Gercek bir Paper sunucusu baslatir, mineflayer botlariyla kayit/giris/kod/alt hesap/ban senaryolarini oynatir,
 * konsol ciktisinda tek bir hata/exception bile varsa testi basarisiz sayar.
 *
 * Kullanim: node e2e.js <sunucu-klasoru> <mc-surumu>
 */
const { spawn, execFileSync } = require('child_process');
const fs = require('fs');
const path = require('path');
const mineflayer = require('mineflayer');

const SERVER_DIR = path.resolve(process.argv[2] || 'server');
const MC = process.argv[3] || '1.21.4';
const JAVA_OPTS = ['-Xms512M', '-Xmx1536M', '-Dcom.mojang.eula.agree=true'];

let BOTS = true;
try {
  const tested = mineflayer.testedVersions || [];
  BOTS = tested.indexOf(MC) >= 0;
} catch (e) {
  BOTS = false;
}
if (process.env.E2E_BOTS === 'false') BOTS = false;

const lines = [];
let waiters = [];
const logFile = fs.createWriteStream(path.join(SERVER_DIR, 'e2e-console.log'));
const passed = [];

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const stripAnsi = (s) => s.replace(/\x1b\[[0-9;]*[A-Za-z]/g, '').replace(/§[0-9a-fk-orx]/gi, '');

function onLine(raw) {
  const line = stripAnsi(raw);
  lines.push(line);
  logFile.write(line + '\n');
  process.stdout.write('[server] ' + line + '\n');
  for (const w of waiters.slice()) {
    if (w.re.test(line)) {
      waiters = waiters.filter((x) => x !== w);
      clearTimeout(w.timer);
      w.resolve(line);
    }
  }
}

function waitLog(re, ms, from) {
  const start = from || 0;
  for (let i = start; i < lines.length; i++) {
    if (re.test(lines[i])) return Promise.resolve(lines[i]);
  }
  return new Promise((resolve, reject) => {
    const w = { re, resolve };
    w.timer = setTimeout(() => {
      waiters = waiters.filter((x) => x !== w);
      reject(new Error('Server log timeout: ' + re));
    }, ms);
    waiters.push(w);
  });
}

let proc;
function startServer() {
  proc = spawn('java', JAVA_OPTS.concat(['-jar', 'paper.jar', '--nogui']), { cwd: SERVER_DIR });
  let buf = '';
  const feed = (chunk) => {
    buf += chunk.toString('utf8');
    let idx;
    while ((idx = buf.indexOf('\n')) >= 0) {
      onLine(buf.slice(0, idx).replace(/\r$/, ''));
      buf = buf.slice(idx + 1);
    }
  };
  proc.stdout.on('data', feed);
  proc.stderr.on('data', feed);
}

function consoleCmd(cmd) {
  const mark = lines.length;
  proc.stdin.write(cmd + '\n');
  return mark;
}

function step(name) {
  passed.push(name);
  console.log('[e2e] OK - ' + name);
}

// ------------------------------------------------------------------ bot

function createBot(name) {
  return new Promise((resolve, reject) => {
    let spawned = false;
    const bot = mineflayer.createBot({
      host: '127.0.0.1',
      port: 25565,
      username: name,
      version: MC,
      auth: 'offline',
      checkTimeoutInterval: 120000,
      hideErrors: true,
    });
    bot.msgs = [];
    bot.waiters = [];
    bot.on('messagestr', (m) => {
      const s = String(m);
      bot.msgs.push(s);
      console.log('[' + name + '] ' + s);
      for (const w of bot.waiters.slice()) {
        if (w.re.test(s)) {
          bot.waiters = bot.waiters.filter((x) => x !== w);
          clearTimeout(w.timer);
          w.resolve(s);
        }
      }
    });
    bot.on('kicked', (reason) => {
      bot.kickReason = typeof reason === 'string' ? reason : JSON.stringify(reason);
      console.log('[' + name + '] kicked: ' + bot.kickReason);
    });
    // Test botu kutuphanesinin paket cozme hatalari testi cokertmesin (eklentiyle ilgisi yok)
    bot.on('error', (e) => console.log('[' + name + '] client error (ignored): ' + (e && e.message)));
    const timer = setTimeout(() => {
      if (!spawned) reject(new Error(name + ' could not spawn within 45s' + (bot.kickReason ? ' (kicked: ' + bot.kickReason + ')' : '')));
    }, 45000);
    bot.once('spawn', () => {
      spawned = true;
      clearTimeout(timer);
      resolve(bot);
    });
    bot.once('end', (r) => {
      bot.ended = true;
      console.log('[' + name + '] disconnected: ' + r);
      if (!spawned) {
        clearTimeout(timer);
        reject(new Error(name + ' disconnected before spawn: ' + r + (bot.kickReason ? ' / ' + bot.kickReason : '')));
      }
    });
    bot.expect = (re, ms, from) => {
      const start = from || 0;
      for (let i = start; i < bot.msgs.length; i++) {
        if (re.test(bot.msgs[i])) return Promise.resolve(bot.msgs[i]);
      }
      return new Promise((res, rej) => {
        const w = { re, resolve: res };
        w.timer = setTimeout(() => {
          bot.waiters = bot.waiters.filter((x) => x !== w);
          const last = bot.msgs.slice(-5).join(' || ');
          rej(new Error(name + ' did not receive ' + re + (bot.kickReason ? ' (kicked: ' + bot.kickReason + ')' : '')
            + (bot.ended ? ' (disconnected)' : '') + ' last: ' + last));
        }, ms || 15000);
        bot.waiters.push(w);
      });
    };
    bot.cmd = (text) => {
      const mark = bot.msgs.length;
      bot.chat(text);
      return mark;
    };
  });
}

async function quit(bot) {
  try {
    bot.quit();
  } catch (e) {
    // yok say
  }
  await sleep(1500);
}

function setLanguage(code) {
  const cfg = path.join(SERVER_DIR, 'plugins', 'KayitPlugin', 'config.yml');
  const text = fs.readFileSync(cfg, 'utf8').replace(/^language:.*$/m, 'language: ' + code);
  fs.writeFileSync(cfg, text, 'utf8');
}


// ------------------------------------------------------------------ e-posta (sahte SMTP)

const MAIL_DIR = process.env.MAIL_DIR || '';
const BAN_CMD = process.env.BAN_CMD || 'ban';
const UNBAN_CMD = process.env.UNBAN_CMD || 'pardon';
const EXPECT_PROVIDER = process.env.EXPECT_PROVIDER || '';
// RoseAC testi: 'memory' (varsayilan calisma), 'sqlite' ya da 'mysql' (yalnizca veritabanindan okuma)
const ROSEAC = process.env.ROSEAC || '';
const DB_LINE = process.env.KAYIT_MYSQL ? /Veritabanı: MySQL/ : /Veritabanı: SQLite/;

function mailCount() {
  if (!MAIL_DIR || !fs.existsSync(MAIL_DIR)) return 0;
  return fs.readdirSync(MAIL_DIR).filter((f) => f.endsWith('.json')).length;
}

async function waitMail(to, fromIndex, ms) {
  const deadline = Date.now() + (ms || 20000);
  while (Date.now() < deadline) {
    if (MAIL_DIR && fs.existsSync(MAIL_DIR)) {
      const files = fs.readdirSync(MAIL_DIR).filter((f) => f.endsWith('.json')).sort();
      for (let i = fromIndex; i < files.length; i++) {
        const mail = JSON.parse(fs.readFileSync(path.join(MAIL_DIR, files[i]), 'utf8'));
        if (mail.to.indexOf(to.toLowerCase()) >= 0) return mail;
      }
    }
    await sleep(300);
  }
  throw new Error('No email received for ' + to);
}

function codeOf(mail) {
  const m = /\b(\d{6})\b/.exec(mail.body.replace(/<[^>]+>/g, ' '));
  if (!m) throw new Error('No code in email: ' + mail.subject);
  return m[1];
}

async function mailScenario() {
  // Yonetici test e-postasi
  let mailMark = mailCount();
  let mark = consoleCmd('kayitsistemi testmail admin@kayit.test');
  await waitLog(/Test e-postası başarıyla gönderildi/, 30000, mark);
  const test = await waitMail('admin@kayit.test', mailMark);
  if (!/Test/.test(test.subject)) throw new Error('Unexpected test mail subject: ' + test.subject);
  step('SMTP test email delivered');

  // E-postali kayit + kod
  let bot = await createBot('MailBot');
  await bot.expect(/\/kayitol/, 15000);
  mailMark = mailCount();
  let m = bot.cmd('/kayitol mailpass1 mailbot@kayit.test');
  await bot.expect(/Doğrulama kodu/, 20000, m);
  let mail = await waitMail('mailbot@kayit.test', mailMark);
  const regCode = codeOf(mail);
  if (!/Kayıt Doğrulama Kodu/.test(mail.subject)) throw new Error('Wrong subject: ' + mail.subject);
  step('Registration code email delivered (UTF-8 subject, HTML body)');
  m = bot.cmd('/kod 000000');
  await bot.expect(/Yanlış kod/, 10000, m);
  m = bot.cmd('/kod gonder');
  await bot.expect(/beklemelisin/, 10000, m);
  step('Wrong code + resend cooldown');
  m = bot.cmd('/kod ' + regCode);
  await bot.expect(/Kayıt başarılı/, 15000, m);
  step('Register with email code');
  await quit(bot);

  // E-posta kodlu giris
  bot = await createBot('MailBot');
  await bot.expect(/\/giris/, 15000);
  mailMark = mailCount();
  m = bot.cmd('/giris mailpass1');
  await bot.expect(/Giriş kodu/, 15000, m);
  mail = await waitMail('mailbot@kayit.test', mailMark);
  m = bot.cmd('/kod ' + codeOf(mail));
  await bot.expect(/Giriş başarılı/, 15000, m);
  step('Login with email code (2FA)');

  // E-posta degistirme
  mailMark = mailCount();
  m = bot.cmd('/eposta degistir mailbot@kayit.test yeni@kayit.test');
  await bot.expect(/Doğrulama kodu/, 15000, m);
  mail = await waitMail('yeni@kayit.test', mailMark);
  m = bot.cmd('/kod ' + codeOf(mail));
  await bot.expect(/değiştirildi/, 15000, m);
  await waitMail('mailbot@kayit.test', mailMark);
  step('Email change with code + notification to old address');

  // Sifre degistirme
  m = bot.cmd('/sifredegistir mailpass1 mailpass2');
  await bot.expect(/Şifren başarıyla değiştirildi/, 15000, m);
  step('Change password');
  await quit(bot);
}

// ------------------------------------------------------------------ RoseAC

async function roseacScenario(testBot) {
  // Sorgulanan oyuncunun kendisi banli (RoseAC onu oyundan atar)
  let mark = consoleCmd('ban TestBot 3d kendi bani');
  await sleep(1500);
  if (!testBot.ended) throw new Error('RoseAC did not kick TestBot');
  mark = consoleCmd('hesaplar TestBot');
  await waitLog(/TestBot ŞU AN BANLI/, 15000, mark);
  await waitLog(/TestBot.*sorgulanan.*kendi bani sebebiyle ban yedi.*bitiş/, 5000, mark);
  mark = consoleCmd('hesaplar AltBot');
  await waitLog(/AltBot banlı değil ama 1 banlı alt hesabı var/, 15000, mark);
  consoleCmd('unban TestBot');
  await sleep(1000);
  mark = consoleCmd('hesaplar TestBot');
  await waitLog(/TestBot.*sorgulanan.*Önceden banlandı: kendi bani/, 15000, mark);
  step('RoseAC: queried player banned / unbanned instantly');

  // Sunucuya hic girmemis ama banlanmis oyuncu
  consoleCmd('ban HicGirmemis spam testi');
  await sleep(1000);
  mark = consoleCmd('hesaplar HicGirmemis');
  await waitLog(/HicGirmemis ŞU AN BANLI/, 15000, mark);
  await waitLog(/HicGirmemis.*kayıtsız.*spam testi sebebiyle ban yedi.*kalıcı/, 5000, mark);
  consoleCmd('unban HicGirmemis');
  await sleep(1000);
  mark = consoleCmd('hesaplar HicGirmemis');
  await waitLog(/HicGirmemis.*Önceden banlandı: spam testi/, 15000, mark);
  step('RoseAC: banned player who never registered');

  mark = consoleCmd('kayitsistemi bilgi');
  await waitLog(/Ban kaynakları:.*RoseAC AKTİF/, 10000, mark);
  step('RoseAC listed as active ban source');
  if (ROSEAC === 'memory') {
    const slow = lines.find((l) => /bans will be read from its database/.test(l));
    if (slow) throw new Error('Live RoseAC connection not used: ' + slow);
    step('RoseAC: live connection in use');
  }

  if (ROSEAC === 'mysql') {
    const sql = (q) => execFileSync('mysql', ['-h127.0.0.1', '-uroot', '-proot', 'roseac', '-e', q], { stdio: 'pipe' });
    const row = (uuid, name, reason) => sql('INSERT INTO roseac_yasak (zaman, uuid, oyuncu, ad, ip, sebep, yetkili, kaynak, '
      + "bitis, kaldiran, kaldirma_zamani, kaldirma_sebebi) VALUES (" + Date.now() + ", '" + uuid + "', '" + name + "', '"
      + name.toLowerCase() + "', '127.0.0.1', '" + reason + "', 'Yetkili', 'Discord', 0, NULL, 0, '')");
    row('-', 'YabanciAlt', 'baska sunucu');
    row('ip', 'IpBanli', 'adres yasagi');
    mark = consoleCmd('hesaplar TestBot');
    await waitLog(/YabanciAlt.*kayıtsız.*baska sunucu sebebiyle ban yedi.*Yetkili/, 15000, mark);
    await waitLog(/IP yasağı 127\.0\.\*\.\*: adres yasagi/, 5000, mark);
    sql("DELETE FROM roseac_yasak WHERE ip = '127.0.0.1'");
    step('RoseAC: unregistered banned alt on the same IP + IP ban');
  }
}

// ------------------------------------------------------------------ limitler

/** TestBot iceride; AltBot ikinci oturum, SessBot ucuncu: sinir 2. */
async function sessionLimitScenario() {
  const alt = await createBot('AltBot');
  await alt.expect(/\/giris/, 15000);
  let m = alt.cmd('/giris altpass1');
  await alt.expect(/Giriş başarılı/, 15000, m);
  const third = await createBot('SessBot');
  await third.expect(/\/kayitol/, 15000);
  m = third.cmd('/kayitol sesspass1');
  await third.expect(/aynı anda en fazla 2/, 15000, m);
  await quit(third);
  await quit(alt);
  step('Session limit per IP also covers registration');
}

/** Yanlis sifre siniri yeniden baglanarak asilamaz. */
async function lockoutScenario() {
  const alt = await createBot('AltBot');
  await alt.expect(/\/giris/, 15000);
  for (let i = 0; i < 5; i++) {
    const m = alt.cmd('/giris yanlis' + i);
    if (i < 4) await alt.expect(/Yanlış şifre/, 15000, m);
  }
  for (let i = 0; i < 40 && !alt.ended; i++) await sleep(250);
  if (!alt.ended) throw new Error('AltBot was not kicked after 5 wrong passwords');
  await sleep(4500); // sunucunun baglanti araligi siniri
  let refused = '';
  try {
    const again = await createBot('AltBot');
    await quit(again);
  } catch (e) {
    refused = e.message;
  }
  if (!/bekle/.test(refused)) throw new Error('Lockout not applied after reconnect: ' + refused);
  await sleep(4500);
  step('Wrong-password lockout survives reconnect');
}

// ------------------------------------------------------------------ senaryo

async function consoleScenario() {
  let mark = consoleCmd('kayitsistemi bilgi');
  await waitLog(/Kayıt Sistemi/, 10000, mark);
  await waitLog(DB_LINE, 5000, mark);
  step('Admin info (console)');
  mark = consoleCmd('hesaplar YokBoyleBiri');
  await waitLog(/Kayıtlı oyuncu bulunamadı/, 10000, mark);
  step('/hesaplar unknown player (console)');
  mark = consoleCmd('sifresifirla YokBoyleBiri');
  await waitLog(/kayıtlı değil/, 10000, mark);
  step('Admin reset unknown player (console)');
  setLanguage('en');
  mark = consoleCmd('kayitsistemi yenile');
  await waitLog(/reloaded|yeniden yüklendi/, 15000, mark);
  await sleep(1500);
  mark = consoleCmd('authsystem info');
  await waitLog(/Auth System/, 10000, mark);
  step('Language switch + English admin command (console)');
}

async function scenario() {
  await waitLog(/Done \(/, 360000);
  await waitLog(/KayitPlugin v2\.\d+\.\d+ etkin/, 5000);
  step('Plugin enabled on server start');
  if (MAIL_DIR) {
    await waitLog(/SMTP bağlantı testi BAŞARILI/, 30000);
    step('SMTP connection test on startup');
  }
  if (EXPECT_PROVIDER) {
    await waitLog(new RegExp('Ban kaynağı aktif: ' + EXPECT_PROVIDER.replace(/[/]/g, '\\/')), 30000);
    step('Ban source detected: ' + EXPECT_PROVIDER);
  }
  await sleep(3000);
  if (!BOTS) {
    console.log('::notice title=MC ' + MC + '::mineflayer does not support ' + MC + ' - running console scenario');
    await consoleScenario();
    return;
  }

  // 1) Alt hesap kaydi
  let alt = await createBot('AltBot');
  await alt.expect(/\/kayitol/, 15000);
  let m = alt.cmd('/kayitol altpass1');
  await alt.expect(/Kayıt başarılı/, 15000, m);
  step('Register (AltBot)');
  await quit(alt);

  // 2) Ana hesap: kisa sifre, giris oncesi sohbet, kayit, yetkisiz admin komutu
  let bot = await createBot('TestBot');
  await bot.expect(/\/kayitol/, 15000);
  m = bot.cmd('selam');
  await bot.expect(/Sohbet için önce giriş/, 10000, m);
  step('Chat blocked before login');
  m = bot.cmd('/spawn');
  await bot.expect(/önce giriş yapmalısın|Unknown|Bilinmeyen|incomplete/i, 10000, m);
  step('Commands blocked before login');
  m = bot.cmd('/kayitol abc');
  await bot.expect(/çok kısa/, 10000, m);
  step('Password min-length enforced');
  m = bot.cmd('/kayitol 12345678901234567890');
  await bot.expect(/çok uzun/, 10000, m);
  step('Password max-length enforced');
  m = bot.cmd('/kayitol testpass1');
  await bot.expect(/Kayıt başarılı/, 15000, m);
  step('Register (TestBot)');
  m = bot.cmd('/hesaplar TestBot');
  await bot.expect(/yetkin yok|Unknown|Bilinmeyen|incomplete/i, 10000, m);
  step('/hesaplar hidden for players without permission');
  await quit(bot);

  // 3) Giris: yanlis sifre, dogru sifre, sohbet
  bot = await createBot('TestBot');
  await bot.expect(/\/giris/, 15000);
  m = bot.cmd('/giris yanlis99');
  await bot.expect(/Yanlış şifre/, 15000, m);
  step('Wrong password rejected');
  m = bot.cmd('/giris testpass1');
  await bot.expect(/Giriş başarılı/, 15000, m);
  step('Login');
  let mark = lines.length;
  bot.chat('merhaba dunya');
  await waitLog(/merhaba dunya/, 10000, mark);
  step('Chat works after login');
  m = bot.cmd('/kod 123456');
  await bot.expect(/Bekleyen bir doğrulama/, 10000, m);
  step('Code command without pending action');
  await quit(bot);

  if (MAIL_DIR) {
    await mailScenario();
  }

  // 4) Ban -> alt hesap uyarisi
  mark = consoleCmd(BAN_CMD + ' AltBot hile testi');
  // RoseAC aninda okunur; digerleri komuttan ~3 sn sonra
  await sleep(ROSEAC ? 1000 : 6000);
  mark = lines.length;
  bot = await createBot('TestBot');
  await waitLog(/Banlı alt hesap tespiti: TestBot -> AltBot/, 20000, mark);
  step('Banned-alt staff alert on join');
  m = bot.cmd('/giris testpass1');
  await bot.expect(/Giriş başarılı/, 15000, m);

  mark = consoleCmd('hesaplar TestBot');
  await waitLog(/AltBot.*hile testi sebebiyle ban yedi/, 15000, mark);
  await waitLog(/TestBot.*sorgulanan.*Temiz/, 5000, mark);
  await waitLog(/TestBot banlı değil ama 1 banlı alt hesabı var/, 5000, mark);
  step('/hesaplar shows banned alt with reason, date and staff');

  // 5) Unban -> 1 dakika icinde temiz
  consoleCmd(UNBAN_CMD + ' AltBot');
  await sleep(ROSEAC ? 1000 : 7000);
  mark = consoleCmd('hesaplar TestBot');
  await waitLog(ROSEAC ? /AltBot.*Önceden banlandı: hile testi/ : /AltBot.*(Temiz|Önceden banlandı: hile testi)/, 15000, mark);
  await waitLog(/aktif ban yok/, 5000, mark);
  step('Unban reflected in /hesaplar');
  if (ROSEAC) {
    await roseacScenario(bot);
  } else {
    await sessionLimitScenario();
  }
  await lockoutScenario();

  // 6) Yonetici komutlari
  mark = consoleCmd('kayitsistemi bilgi');
  await waitLog(/Kayıt Sistemi/, 10000, mark);
  await waitLog(DB_LINE, 5000, mark);
  step('Admin info');
  mark = consoleCmd('sifresifirla AltBot');
  await waitLog(/şifresi sıfırlandı/, 10000, mark);
  step('Admin password reset');
  alt = await createBot('AltBot');
  await alt.expect(/\/kayitol/, 15000);
  await quit(alt);
  step('Password reset lifts the lockout');
  await quit(bot);

  // 7) Dil degisimi: komutlar Ingilizceye gecer
  setLanguage('en');
  mark = consoleCmd('kayitsistemi yenile');
  await waitLog(/reloaded|yeniden yüklendi/, 15000, mark);
  await sleep(2000);
  const en = await createBot('EnBot');
  await en.expect(/\/register/, 15000);
  m = en.cmd('/register enpass12');
  await en.expect(/Registration successful/, 15000, m);
  step('Language switch to English (commands + messages)');
  mark = consoleCmd('authsystem info');
  await waitLog(/Auth System/, 10000, mark);
  step('English admin command');
  await quit(en);
}

function scanErrors() {
  const bad = lines.filter((l) =>
    /Error occurred while enabling KayitPlugin/.test(l) ||
    /Could not pass event .* to KayitPlugin/.test(l) ||
    /at com\.jestron\./.test(l) ||
    /com\.jestron\.[\w.$]+(Exception|Error)/.test(l) ||
    (/KayitPlugin/.test(l) && /\b(ERROR|SEVERE)\b/.test(l)) ||
    /Task .* generated an exception/.test(l) && /KayitPlugin/.test(l) ||
    /Ban kaynağı okunamadı/.test(l));
  return bad;
}

async function main() {
  startServer();
  let failure = null;
  try {
    await scenario();
  } catch (e) {
    failure = e;
  }
  try {
    consoleCmd('stop');
  } catch (e) {
    // yok say
  }
  const exited = await Promise.race([
    new Promise((r) => proc.once('exit', () => r(true))),
    sleep(90000).then(() => false),
  ]);
  if (!exited) proc.kill('SIGKILL');
  await sleep(500);

  const bad = scanErrors();
  for (const b of bad.slice(0, 30)) console.log('::error title=MC ' + MC + ' console::' + b);
  if (failure) console.log('::error title=MC ' + MC + '::' + failure.message);
  console.log('\nPassed steps (' + passed.length + '): ' + passed.join(' | '));
  if (failure || bad.length) {
    process.exit(1);
  }
  const from = lines.findIndex((l) => /TestBot ŞU AN BANLI/.test(l));
  if (from >= 2) {
    console.log('::notice title=hesaplar ' + MC + '::' + lines.slice(from - 2, from + 7).join('%0A'));
  }
  console.log('::notice title=MC ' + MC + '::ALL ' + passed.length + ' CHECKS PASSED, 0 plugin errors in console: '
    + passed.join(' | '));
  process.exit(0);
}

process.on('uncaughtException', (e) => {
  console.log('::error title=MC ' + MC + ' uncaught::' + (e && e.message ? e.message : e));
});
process.on('unhandledRejection', (e) => {
  console.log('::error title=MC ' + MC + ' unhandled::' + (e && e.message ? e.message : e));
});

main().catch((e) => {
  console.log('::error::' + (e && e.stack ? e.stack : e));
  process.exit(1);
});
