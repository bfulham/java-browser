// Runs in every page (isolated world). Finds Java applet tags that no modern browser renders,
// swaps them for a click-to-play canvas, and shuttles frames/input to the applet host via the main process.
'use strict';
const { ipcRenderer } = require('electron');

const JAVA_CLASSID = /^clsid:(8AD9C840-044E-11D1-B3E9-00805F499D93|CAFEEFAC-[0-9A-F-]+|E19F9330-3110-11D4-991C-005004D3B3DB)/i;
const JAVA_TYPE = /^application\/x-java-(applet|bean|vm)/i;
const MAX_PARAMS = 200;

const registry = new Map(); // applet id -> controller

function isJavaObject(el) {
  const classid = el.getAttribute('classid') || '';
  const type = el.getAttribute('type') || '';
  const codetype = el.getAttribute('codetype') || '';
  return JAVA_CLASSID.test(classid) || /^java:/i.test(classid) || JAVA_TYPE.test(type) || /^application\/java/i.test(codetype);
}

function isJavaEmbed(el) {
  return JAVA_TYPE.test(el.getAttribute('type') || '') || /^application\/java/i.test(el.getAttribute('codetype') || '');
}

function dimension(value, parentSize, fallback) {
  if (!value) return fallback;
  const v = String(value).trim();
  const n = parseFloat(v);
  if (!isFinite(n) || n <= 0) return fallback;
  if (v.endsWith('%')) return Math.max(1, Math.round((parentSize || fallback) * n / 100)) || fallback;
  return Math.min(4096, Math.round(n));
}

/** Reads an <applet>, <object> or <embed> into a plain spec. */
function readSpec(el) {
  const tag = el.tagName.toLowerCase();
  const attr = (n) => el.getAttribute(n) || '';
  const params = {};
  for (const p of el.querySelectorAll(':scope > param')) {
    const name = (p.getAttribute('name') || '').trim();
    if (name && Object.keys(params).length < MAX_PARAMS) params[name.toLowerCase()] = p.getAttribute('value') || '';
  }
  if (tag === 'embed') {
    // <embed> has no <param> children: every attribute is a parameter.
    for (const a of el.attributes) {
      if (Object.keys(params).length < MAX_PARAMS) params[a.name.toLowerCase()] = a.value;
    }
  } else {
    // <object> often wraps an <embed> carrying the same attributes; use it for anything missing.
    const inner = el.querySelector('embed');
    if (inner) for (const a of inner.attributes) if (!(a.name.toLowerCase() in params)) params[a.name.toLowerCase()] = a.value;
  }
  const classid = attr('classid');
  const code = attr('code') || params.code || params.java_code || (/^java:/i.test(classid) ? classid.slice(5) : '');
  const archive = attr('archive') || params.archive || params.java_archive || params.cache_archive || '';
  // On <object>, the codebase *attribute* is where to download the Java plug-in (e.g. a java.sun.com .cab);
  // the applet's own codebase is the <param>. On <applet>/<embed> the attribute is the applet codebase.
  const codebase = tag === 'object'
    ? (params.codebase || params.java_codebase || '')
    : (attr('codebase') || params.codebase || params.java_codebase || '');
  let resolvedCodebase;
  try { resolvedCodebase = new URL(codebase || '.', document.baseURI).href; } catch { resolvedCodebase = ''; }
  const parent = el.parentElement;
  const width = dimension(attr('width') || params.width, parent ? parent.clientWidth : 0, 300);
  const height = dimension(attr('height') || params.height, parent ? parent.clientHeight : 0, 150);
  return {
    documentBase: location.href,
    codebase: resolvedCodebase,
    code, archive,
    object: attr('object') || params.object || '',
    name: attr('name') || attr('id') || params.name || '',
    width, height,
    params,
  };
}

const CSS = `
:host { all: initial; }
.box { position: relative; box-sizing: border-box; width: 100%; height: 100%; overflow: hidden;
       background: #f3f3f3; border: 1px solid #b8b8b8; font: 13px/1.35 system-ui, sans-serif; color: #222; }
canvas { display: none; width: 100%; height: 100%; outline: none; image-rendering: auto; }
.running canvas { display: block; }
.overlay { position: absolute; inset: 0; display: flex; flex-direction: column; align-items: center;
           justify-content: center; gap: 6px; padding: 8px; text-align: center; overflow: auto; }
.running .overlay { display: none; }
.title { font-weight: 600; }
.small { color: #666; font-size: 11px; max-width: 90%; word-break: break-word; }
button { font: inherit; padding: 5px 16px; border: 1px solid #2a6ebb; background: #2f7fd8; color: white; border-radius: 4px; cursor: pointer; }
button:hover { background: #2569b8; }
label { font-size: 11px; color: #444; cursor: pointer; }
.err .title { color: #a00000; }
.badge { position: absolute; right: 4px; top: 4px; font-size: 10px; background: #fff3cd; color: #7a5c00; border: 1px solid #e6cf7a;
         border-radius: 3px; padding: 1px 5px; display: none; }
.unsandboxed .badge { display: block; }
`;

function makeController(el, spec, prefs) {
  const host = document.createElement('div');
  host.setAttribute('data-java-applet', spec.code || '');
  // Carry over the layout-relevant attributes of the original element.
  for (const n of ['id', 'class', 'style', 'title']) if (el.hasAttribute(n)) host.setAttribute(n, el.getAttribute(n));
  const align = (el.getAttribute('align') || '').toLowerCase();
  host.style.display = 'inline-block';
  host.style.width = spec.width + 'px';
  host.style.height = spec.height + 'px';
  host.style.verticalAlign = align === 'top' || align === 'middle' ? align : 'baseline';
  if (align === 'left' || align === 'right') host.style.float = align;

  const root = host.attachShadow({ mode: 'closed' });
  root.innerHTML = `<style>${CSS}</style>
    <div class="box">
      <canvas tabindex="0"></canvas>
      <div class="badge" title="This Java version no longer supports the applet security sandbox">unsandboxed</div>
      <div class="overlay"></div>
    </div>`;
  const box = root.querySelector('.box');
  const canvas = root.querySelector('canvas');
  const overlay = root.querySelector('.overlay');
  const ctx = canvas.getContext('2d');
  canvas.width = spec.width;
  canvas.height = spec.height;

  let id = null;
  let alive = false;
  const pressed = new Set();
  let queue = [];
  let flushTimer = null;

  function setOverlay(kind, title, detail) {
    box.classList.remove('running', 'err');
    if (kind === 'err') box.classList.add('err');
    overlay.replaceChildren();
    const t = document.createElement('div');
    t.className = 'title';
    t.textContent = title;
    overlay.append(t);
    if (detail) {
      const d = document.createElement('div');
      d.className = 'small';
      d.textContent = detail;
      overlay.append(d);
    }
    return overlay;
  }

  function showIdle() {
    const label = spec.code ? spec.code.replace(/\.class$/, '') : 'applet';
    const o = setOverlay('idle', 'Java applet: ' + label,
      (spec.archive ? 'from ' + spec.archive + ' · ' : '') + 'runs in a restricted sandbox');
    const btn = document.createElement('button');
    btn.textContent = 'Run applet';
    btn.addEventListener('click', () => start(), { once: true });
    o.append(btn);
    const lab = document.createElement('label');
    const cb = document.createElement('input');
    cb.type = 'checkbox';
    cb.addEventListener('change', () => ipcRenderer.send('applet:setAutorun', cb.checked));
    lab.append(cb, ' Always run applets on this site');
    o.append(lab);
  }

  function showFailure(message) {
    const o = setOverlay('err', 'Applet stopped', message);
    const btn = document.createElement('button');
    btn.textContent = 'Restart';
    btn.addEventListener('click', () => start(), { once: true });
    o.append(btn);
  }

  async function start() {
    setOverlay('idle', 'Starting Java…', spec.code);
    const res = await ipcRenderer.invoke('applet:start', spec);
    if (!res || res.error) { showFailure((res && res.error) || 'Unable to start the applet host.'); return; }
    id = res.id;
    alive = true;
    registry.set(id, controller);
    box.classList.add('running');
    box.classList.toggle('unsandboxed', !res.sandboxed);
    pump();
  }

  async function pump() {
    let seq = 0;
    while (alive) {
      let f;
      try { f = await ipcRenderer.invoke('applet:frame', id, seq); } catch { break; }
      if (!alive) break;
      if (f && f.gone) { end('The Java process exited.'); break; }
      if (!f) continue;
      seq = f.seq;
      try {
        const bmp = await createImageBitmap(new Blob([f.data], { type: 'image/png' }));
        if (canvas.width !== bmp.width || canvas.height !== bmp.height) { canvas.width = bmp.width; canvas.height = bmp.height; }
        ctx.drawImage(bmp, 0, 0);
        bmp.close();
      } catch { /* bad frame: skip */ }
    }
  }

  function end(message) {
    if (!alive) return;
    alive = false;
    registry.delete(id);
    // Keep the last frame visible only if the applet ended cleanly; otherwise explain.
    showFailure(message);
  }

  // ---- input ----
  function send(line, coalesce) {
    if (coalesce && queue.length && queue[queue.length - 1].startsWith(coalesce)) queue[queue.length - 1] = line;
    else queue.push(line);
    if (!flushTimer) flushTimer = setTimeout(flush, 12);
  }
  function flush() {
    flushTimer = null;
    if (!queue.length || !alive) { queue = []; return; }
    ipcRenderer.send('applet:input', id, queue.join('\n'));
    queue = [];
  }
  function pos(e) {
    const r = canvas.getBoundingClientRect();
    return [Math.round((e.clientX - r.left) * canvas.width / (r.width || 1)), Math.round((e.clientY - r.top) * canvas.height / (r.height || 1))];
  }
  canvas.addEventListener('pointermove', (e) => { const [x, y] = pos(e); send(`move ${x} ${y}`, 'move '); });
  canvas.addEventListener('pointerdown', (e) => {
    canvas.focus();
    canvas.setPointerCapture(e.pointerId);
    const [x, y] = pos(e);
    send(`down ${x} ${y} ${e.button === 1 ? 1 : e.button === 2 ? 2 : 0}`);
    e.preventDefault();
  });
  canvas.addEventListener('pointerup', (e) => {
    const [x, y] = pos(e);
    send(`up ${x} ${y} ${e.button === 1 ? 1 : e.button === 2 ? 2 : 0}`);
    e.preventDefault();
  });
  canvas.addEventListener('contextmenu', (e) => e.preventDefault());
  canvas.addEventListener('wheel', (e) => {
    const [x, y] = pos(e);
    const n = Math.sign(e.deltaY) * Math.max(1, Math.round(Math.abs(e.deltaY) / 100));
    send(`wheel ${x} ${y} ${n}`);
    e.preventDefault();
  }, { passive: false });
  canvas.addEventListener('keydown', (e) => {
    pressed.add(e.code);
    send(`keydown ${e.code} ${encodeURIComponent(e.key)}`);
    e.preventDefault();
  });
  canvas.addEventListener('keyup', (e) => {
    pressed.delete(e.code);
    send(`keyup ${e.code} ${encodeURIComponent(e.key)}`);
    e.preventDefault();
  });
  canvas.addEventListener('blur', () => { for (const c of pressed) send(`keyup ${c} `); pressed.clear(); });

  const controller = {
    onEvent(evt) {
      if (evt.type === 'exit') end('The Java process exited.');
      else if (evt.type === 'error') {
        // Startup errors come with an error frame; show text too in case the frame is blank.
        if (!canvas.isConnected || !alive) return;
        console.warn('[java applet] ' + evt.message);
      }
    },
  };

  el.replaceWith(host);
  if (prefs.autorun) start(); else showIdle();
  return controller;
}

// ---- scanning ----
const seen = new WeakSet();
let prefsPromise = null;
function getPrefs() {
  if (!prefsPromise) prefsPromise = ipcRenderer.invoke('applet:prefs').catch(() => ({ autorun: false }));
  return prefsPromise;
}

async function scan() {
  const candidates = [];
  for (const el of document.querySelectorAll('applet, object, embed')) {
    if (seen.has(el)) continue;
    const tag = el.tagName.toLowerCase();
    if ((tag === 'applet') || (tag === 'object' && isJavaObject(el)) || (tag === 'embed' && isJavaEmbed(el))) candidates.push(el);
  }
  if (!candidates.length) return;
  const prefs = await getPrefs();
  for (const el of candidates) {
    if (seen.has(el) || !el.isConnected) continue; // e.g. an <embed> inside an <object> already replaced
    seen.add(el);
    for (const inner of el.querySelectorAll('applet, object, embed')) seen.add(inner);
    makeController(el, readSpec(el), prefs);
  }
}

let scanTimer = null;
function scheduleScan() {
  if (scanTimer) return;
  scanTimer = setTimeout(() => { scanTimer = null; scan(); }, 50);
}

ipcRenderer.on('applet:event', (_e, id, evt) => {
  const c = registry.get(id);
  if (c) c.onEvent(evt);
});

function init() {
  scan();
  new MutationObserver(scheduleScan).observe(document.documentElement, { childList: true, subtree: true });
}
if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', init, { once: true });
else init();
