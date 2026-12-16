'use strict';
const { app, BaseWindow, WebContentsView, ipcMain, Menu, session } = require('electron');
const fs = require('fs');
const path = require('path');
const { AppletManager } = require('./applets');

const CHROME_HEIGHT = 96;
const HOME_URL = 'file://' + path.join(__dirname, 'home.html');
const DEBUG_PORT = process.env.JAVA_BROWSER_DEBUG_PORT;
if (DEBUG_PORT) app.commandLine.appendSwitch('remote-debugging-port', DEBUG_PORT);

// ---------------------------------------------------------------- preferences (per-site "always run applets")
let prefs = { autorun: {} };
const prefsFile = () => path.join(app.getPath('userData'), 'prefs.json');
function loadPrefs() { try { prefs = { autorun: {}, ...JSON.parse(fs.readFileSync(prefsFile(), 'utf8')) }; } catch { /* first run */ } }
function savePrefs() { try { fs.mkdirSync(path.dirname(prefsFile()), { recursive: true }); fs.writeFileSync(prefsFile(), JSON.stringify(prefs)); } catch { /* ignore */ } }
const originOf = (url) => { try { const u = new URL(url); return u.protocol === 'file:' ? 'file://' : u.origin; } catch { return ''; } };

// ---------------------------------------------------------------- state
let win = null;
let chromeView = null;
const tabs = new Map();
let activeId = null;
let nextTabId = 1;

const applets = new AppletManager((ownerId, appletId, evt) => {
  if (evt.type === 'setcookie') { storeCookie(evt); return; }
  const tab = [...tabs.values()].find((t) => t.view.webContents.id === ownerId);
  if (!tab) return;
  if (evt.type === 'showDocument') {
    console.log(`[applet ${appletId.slice(0, 4)}] asked the browser to open ${evt.url} (target ${evt.target})`);
    const url = safeUrl(evt.url);
    if (!url) return;
    if (evt.target && !['_self', '_top', '_parent'].includes(evt.target)) createTab(url);
    else tab.view.webContents.loadURL(url);
  } else if (evt.type === 'status') {
    if (process.env.JAVA_BROWSER_DEBUG) console.log(`[applet ${appletId.slice(0, 4)}] status: ${evt.message}`);
    tab.status = evt.message;
    if (tab.id === activeId) sendState();
  } else {
    // errors / exit go to the page so the placeholder can show them
    const rec = applets.applets.get(appletId);
    try { (rec && rec.frame ? rec.frame : tab.view.webContents.mainFrame).send('applet:event', appletId, evt); } catch { /* frame gone */ }
  }
});

// ---------------------------------------------------------------- cookies shared with applets
const browseSession = () => session.fromPartition('persist:browse');

/** Cookies the browser would send to this URL, as a "a=b; c=d" header value (includes HttpOnly ones). */
async function cookieHeaderFor(url) {
  try {
    const list = await browseSession().cookies.get({ url });
    return list.map((c) => `${c.name}=${c.value}`).join('; ');
  } catch { return ''; }
}

/** A Set-Cookie the applet's Java process received: mirror it into the browser so both stay logged in. */
function storeCookie(evt) {
  try {
    const [nv, ...attrs] = String(evt.message).split(';').map((x) => x.trim());
    const eq = nv.indexOf('=');
    if (eq <= 0) return;
    const c = { url: evt.url, name: nv.slice(0, eq), value: nv.slice(eq + 1) };
    for (const a of attrs) {
      const [k, v = ''] = a.split('=');
      const key = k.toLowerCase();
      if (key === 'path' && v) c.path = v;
      else if (key === 'secure') c.secure = true;
      else if (key === 'httponly') c.httpOnly = true;
      else if (key === 'max-age' && !Number.isNaN(+v)) c.expirationDate = Date.now() / 1000 + +v;
    }
    browseSession().cookies.set(c).catch(() => {});
  } catch { /* ignore malformed cookie */ }
}

// ---------------------------------------------------------------- URL handling
function safeUrl(u) {
  try { const p = new URL(u); return ['http:', 'https:', 'file:'].includes(p.protocol) ? p.href : null; } catch { return null; }
}

function normalize(input) {
  const s = String(input || '').trim();
  if (!s) return HOME_URL;
  if (/^(https?|file):\/\//i.test(s)) return safeUrl(s) || HOME_URL;
  if (/^[\w-]+(\.[\w-]+)*(:\d+)?(\/.*)?$/.test(s) && (s.includes('.') || /^localhost/.test(s))) return 'http://' + s;
  return 'https://duckduckgo.com/html/?q=' + encodeURIComponent(s);
}

// ---------------------------------------------------------------- layout & tabs
function layout() {
  if (!win) return;
  const { width, height } = win.getContentBounds();
  chromeView.setBounds({ x: 0, y: 0, width, height: CHROME_HEIGHT });
  const tab = tabs.get(activeId);
  if (tab) tab.view.setBounds({ x: 0, y: CHROME_HEIGHT, width, height: Math.max(0, height - CHROME_HEIGHT) });
}

function sendState() {
  if (!chromeView || chromeView.webContents.isDestroyed()) return;
  const active = tabs.get(activeId);
  const wc = active && active.view.webContents;
  chromeView.webContents.send('state', {
    tabs: [...tabs.values()].map((t) => ({ id: t.id, title: t.title, loading: t.loading })),
    activeId,
    url: active ? active.url : '',
    canGoBack: !!wc && wc.navigationHistory.canGoBack(),
    canGoForward: !!wc && wc.navigationHistory.canGoForward(),
    loading: !!active && active.loading,
    status: active ? active.status : '',
  });
}

function createTab(url) {
  const view = new WebContentsView({
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      sandbox: true, contextIsolation: true, nodeIntegration: false, nodeIntegrationInSubFrames: true,
      partition: 'persist:browse',
    },
  });
  const tab = { id: nextTabId++, view, title: 'New Tab', url: '', loading: false, status: '' };
  tabs.set(tab.id, tab);
  const wc = view.webContents;
  const touch = () => { tab.url = wc.getURL(); sendState(); };
  wc.on('page-title-updated', (_e, title) => { tab.title = title; sendState(); });
  wc.on('did-navigate', touch);
  wc.on('did-navigate-in-page', touch);
  wc.on('did-start-loading', () => { tab.loading = true; sendState(); });
  wc.on('did-stop-loading', () => { tab.loading = false; tab.title = wc.getTitle() || tab.url; touch(); });
  wc.on('did-fail-load', (_e, code, desc, failedUrl, isMain) => {
    if (isMain && code !== -3) wc.loadURL('data:text/html;charset=utf-8,' + encodeURIComponent(
      `<body style="font:15px system-ui;padding:3em"><h2>Can't open this page</h2><p>${esc(failedUrl)}</p><p><b>${esc(desc)}</b></p>` +
      `<p style="color:#666">Very old sites often use SSLv3/TLS 1.0, which modern browsers (and this one) refuse. Try the http:// address if the site offers one.</p></body>`));
  });
  wc.on('did-start-navigation', (details) => {
    if (details.isMainFrame && !details.isSameDocument) { applets.stopFor(wc.id); tab.status = ''; }
  });
  wc.on('before-input-event', (event, input) => { if (shortcut(input)) event.preventDefault(); });
  wc.on('destroyed', () => applets.stopFor(wc.id));
  wc.setWindowOpenHandler(({ url: target }) => { const u = safeUrl(target); if (u) createTab(u); return { action: 'deny' }; });
  switchTab(tab.id);
  wc.loadURL(normalize(url));
  return tab;
}

const esc = (s) => String(s).replace(/[&<>"]/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c]));

function switchTab(id) {
  const next = tabs.get(id);
  if (!next) return;
  const cur = tabs.get(activeId);
  if (cur && cur !== next) win.contentView.removeChildView(cur.view);
  activeId = id;
  win.contentView.addChildView(next.view);
  layout();
  next.view.webContents.focus();
  sendState();
}

function closeTab(id) {
  const tab = tabs.get(id);
  if (!tab) return;
  const order = [...tabs.keys()];
  const idx = order.indexOf(id);
  win.contentView.removeChildView(tab.view);
  applets.stopFor(tab.view.webContents.id);
  tabs.delete(id);
  tab.view.webContents.close();
  if (!tabs.size) { createTab(HOME_URL); return; }
  if (activeId === id) switchTab(order[idx + 1] ?? order[idx - 1]);
  else sendState();
}

function active() { return tabs.get(activeId); }

function shortcut(input) {
  if (input.type !== 'keyDown') return false;
  const ctrl = input.control || input.meta;
  const k = input.key.toLowerCase();
  const wc = active() && active().view.webContents;
  if (ctrl && k === 't') { createTab(HOME_URL); chromeView.webContents.focus(); chromeView.webContents.send('focus-url'); return true; }
  if (ctrl && k === 'w') { closeTab(activeId); return true; }
  if (ctrl && k === 'l') { chromeView.webContents.focus(); chromeView.webContents.send('focus-url'); return true; }
  if ((ctrl && k === 'r') || k === 'f5') { wc && wc.reload(); return true; }
  if (input.alt && k === 'arrowleft') { wc && wc.navigationHistory.goBack(); return true; }
  if (input.alt && k === 'arrowright') { wc && wc.navigationHistory.goForward(); return true; }
  if (ctrl && k === 'tab') {
    const ids = [...tabs.keys()];
    switchTab(ids[(ids.indexOf(activeId) + (input.shift ? ids.length - 1 : 1)) % ids.length]);
    return true;
  }
  if (k === 'f12' && wc) { wc.toggleDevTools(); return true; }
  return false;
}

// ---------------------------------------------------------------- chrome (toolbar) IPC
const fromChrome = (e) => chromeView && e.sender === chromeView.webContents;
ipcMain.on('chrome:navigate', (e, text) => { if (fromChrome(e) && active()) active().view.webContents.loadURL(normalize(text)); });
ipcMain.on('chrome:back', (e) => { if (fromChrome(e) && active()) active().view.webContents.navigationHistory.goBack(); });
ipcMain.on('chrome:forward', (e) => { if (fromChrome(e) && active()) active().view.webContents.navigationHistory.goForward(); });
ipcMain.on('chrome:reload', (e) => { if (fromChrome(e) && active()) active().view.webContents.reload(); });
ipcMain.on('chrome:stop', (e) => { if (fromChrome(e) && active()) active().view.webContents.stop(); });
ipcMain.on('chrome:newtab', (e) => { if (fromChrome(e)) { createTab(HOME_URL); chromeView.webContents.focus(); chromeView.webContents.send('focus-url'); } });
ipcMain.on('chrome:closetab', (e, id) => { if (fromChrome(e)) closeTab(id); });
ipcMain.on('chrome:switchtab', (e, id) => { if (fromChrome(e)) switchTab(id); });
ipcMain.on('chrome:ready', (e) => { if (fromChrome(e)) sendState(); });
ipcMain.on('chrome:shortcut', (e, input) => { if (fromChrome(e)) shortcut(input); });

// ---------------------------------------------------------------- applet IPC (from page preloads)
function intIn(v, lo, hi, d) { const n = Math.round(Number(v)); return Number.isFinite(n) ? Math.min(hi, Math.max(lo, n)) : d; }

/** Validates what a (possibly hostile) page asked us to run. Never trust the page. */
function sanitizeSpec(spec, senderUrl, frame) {
  const doc = safeUrl(senderUrl);
  if (!doc || !spec || typeof spec !== 'object') return { error: 'This page cannot run applets.' };
  const remote = !doc.startsWith('file:');
  let codebase = safeUrl(spec.codebase) || new URL('.', doc).href;
  if (remote && codebase.startsWith('file:')) return { error: 'A web page may not load applet code from local files.' };
  if (!codebase.endsWith('/')) codebase += '/';
  const out = {
    documentbase: doc, codebase,
    code: String(spec.code || '').slice(0, 300),
    object: String(spec.object || '').slice(0, 300),
    name: String(spec.name || '').slice(0, 100),
    width: intIn(spec.width, 1, 4096, 300), height: intIn(spec.height, 1, 4096, 150),
    params: {}, frame,
  };
  const archives = [];
  for (const a of String(spec.archive || '').split(/[,;\s]+/).filter(Boolean).slice(0, 50)) {
    let u;
    try { u = new URL(a, codebase); } catch { continue; }
    if (!['http:', 'https:', 'file:'].includes(u.protocol) || (remote && u.protocol === 'file:')) continue;
    archives.push(a);
  }
  out.archive = archives.join(',');
  let n = 0;
  for (const [k, v] of Object.entries(spec.params || {})) {
    if (n++ >= 200) break;
    out.params[String(k).slice(0, 100)] = String(v).slice(0, 10000);
  }
  return out;
}

ipcMain.handle('applet:prefs', (e) => ({ autorun: !!prefs.autorun[originOf(e.senderFrame.url)] }));
ipcMain.on('applet:setAutorun', (e, on) => {
  const o = originOf(e.senderFrame.url);
  if (!o) return;
  if (on) prefs.autorun[o] = true; else delete prefs.autorun[o];
  savePrefs();
});
ipcMain.handle('applet:start', async (e, spec) => {
  const clean = sanitizeSpec(spec, e.senderFrame.url, e.senderFrame);
  if (clean.error) return clean;
  clean.cookies = await cookieHeaderFor(clean.codebase);
  if (process.env.JAVA_BROWSER_DEBUG) clean.debug = 'true';
  return applets.start(e.sender.id, clean);
});
ipcMain.handle('applet:frame', (e, id, seq) => applets.frame(String(id), e.sender.id, seq));
ipcMain.on('applet:input', (e, id, text) => applets.input(String(id), e.sender.id, text));

// ---------------------------------------------------------------- startup
app.whenReady().then(() => {
  loadPrefs();
  Menu.setApplicationMenu(null);
  win = new BaseWindow({ width: 1200, height: 820, title: 'Java Browser', backgroundColor: '#ffffff' });
  chromeView = new WebContentsView({
    webPreferences: { preload: path.join(__dirname, 'chrome-preload.js'), sandbox: true, contextIsolation: true },
  });
  win.contentView.addChildView(chromeView);
  chromeView.webContents.loadFile(path.join(__dirname, 'chrome.html'));
  chromeView.webContents.on('before-input-event', (event, input) => { if (shortcut(input)) event.preventDefault(); });
  win.on('resize', layout);
  win.on('closed', () => { win = null; app.quit(); });
  const start = process.argv.slice(1).find((a) => /^(https?|file):\/\//i.test(a));
  createTab(start || HOME_URL);
});

app.on('before-quit', () => applets.stopAll());
app.on('window-all-closed', () => app.quit());
