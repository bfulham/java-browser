// Manages applet host JVMs. Like the old Java plug-in, applets from the same server share one JVM (and one
// private virtual X display), because real applets keep state such as a login in static fields and expect the
// next applet on the next page to see it. The JVM outlives pages; applets are created and destroyed inside it.
'use strict';
const { spawn } = require('child_process');
const crypto = require('crypto');
const fs = require('fs');
const os = require('os');
const path = require('path');

const HOST_DIR = path.join(__dirname, '..', 'build', 'host');
const IDLE_MS = 30 * 60 * 1000; // stop an idle JVM (and forget its in-memory state) after this long
const SCREEN = { w: 4096, h: 3072 };

/** Escape a string for java.util.Properties, which also tolerates \uXXXX escapes. */
function esc(s, isKey) {
  let out = '';
  for (let i = 0; i < s.length; i++) {
    const c = s[i];
    const code = s.charCodeAt(i);
    if (c === '\\') out += '\\\\';
    else if (c === '\n') out += '\\n';
    else if (c === '\r') out += '\\r';
    else if (c === '\t') out += '\\t';
    else if ((isKey && ' =:#!'.includes(c)) || (!isKey && i === 0 && c === ' ')) out += '\\' + c;
    else if (code < 32 || code > 126) out += '\\u' + code.toString(16).padStart(4, '0');
    else out += c;
  }
  return out;
}

function javaCommand() {
  if (process.env.JAVA_BROWSER_JAVA) return process.env.JAVA_BROWSER_JAVA;
  if (process.env.JAVA_HOME) return path.join(process.env.JAVA_HOME, 'bin', 'java');
  return 'java';
}

/** Starts a private Xvfb and resolves with { proc, display }, or rejects if Xvfb is unavailable. */
function startXvfb() {
  return new Promise((resolve, reject) => {
    const proc = spawn('Xvfb', ['-displayfd', '3', '-screen', '0', `${SCREEN.w}x${SCREEN.h}x24`, '-nolisten', 'tcp'],
      { stdio: ['ignore', 'ignore', 'ignore', 'pipe'] });
    let buf = '';
    const timer = setTimeout(() => { proc.kill(); reject(new Error('Xvfb did not start')); }, 10000);
    proc.stdio[3].on('data', (d) => {
      buf += d;
      if (buf.includes('\n')) { clearTimeout(timer); resolve({ proc, display: ':' + buf.trim() }); }
    });
    proc.on('error', (e) => { clearTimeout(timer); reject(e); });
    proc.on('exit', (code) => { clearTimeout(timer); reject(new Error('Xvfb exited with ' + code)); });
  });
}

/** Applets share a JVM when they come from the same server (the same codebase for file: URLs). */
function groupKey(codebase) {
  const u = new URL(codebase);
  return u.protocol === 'file:' ? codebase : u.origin;
}

class AppletManager {
  /** @param {(ownerId:number|null, appletId:string|null, evt:object)=>void} onEvent */
  constructor(onEvent) {
    this.onEvent = onEvent;
    this.applets = new Map(); // page-level id -> record
    this.groups = new Map(); // key -> group
  }

  /** Gets the running JVM for this server, starting it if needed. Resolves to the group or { error }. */
  _group(spec) {
    const key = groupKey(spec.codebase);
    let g = this.groups.get(key);
    if (!g) {
      g = { key, dead: false, applets: new Map(), idleTimer: null, ready: null };
      this.groups.set(key, g);
      g.ready = this._launch(g, spec);
    }
    return g.ready.then((r) => (r && r.error ? r : g));
  }

  async _launch(g, spec) {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'java-browser-'));
    g.dir = dir;
    g.token = crypto.randomBytes(16).toString('hex');
    const fail = (error) => { this._killGroup(g); return { error }; };

    try {
      g.xvfb = await startXvfb();
    } catch (e) {
      return fail(e.code === 'ENOENT'
        ? 'Running applets needs Xvfb (a virtual display). Install it, e.g. "sudo apt install xvfb", and try again.'
        : 'Could not start the virtual display: ' + e.message);
    }
    const lines = [`token=${g.token}`, `codebase=${esc(spec.codebase, false)}`, `screenw=${SCREEN.w}`, `screenh=${SCREEN.h}`,
      `cookies=${esc(spec.cookies || '', false)}`];
    if (spec.debug) lines.push('debug=true');
    const propsFile = path.join(dir, 'host.properties');
    fs.writeFileSync(propsFile, lines.join('\n'), { mode: 0o600 });

    const proc = spawn(javaCommand(), [
      '-Djava.security.manager=allow', '-Xmx512m', '-Djava.awt.headless=false',
      '-cp', HOST_DIR, 'AppletHost', propsFile,
    ], { env: { ...process.env, DISPLAY: g.xvfb.display }, stdio: ['ignore', 'pipe', 'pipe'] });
    g.proc = proc;

    let startupLog = '';
    const ready = new Promise((resolve) => {
      let buf = '';
      proc.stdout.on('data', (d) => {
        buf += d;
        let i;
        while ((i = buf.indexOf('\n')) >= 0) {
          const line = buf.slice(0, i).replace(/\r$/, '');
          buf = buf.slice(i + 1);
          if (line.startsWith('READY ')) {
            resolve(Object.fromEntries(line.slice(6).split(' ').map((kv) => kv.split('='))));
          } else if (line.startsWith('EVT ')) {
            let evt;
            try { evt = JSON.parse(line.slice(4)); } catch { continue; }
            this._dispatch(g, evt);
          } else {
            console.log(`[java ${g.key}] ${line}`);
          }
        }
      });
      proc.stderr.on('data', (d) => {
        startupLog += d;
        // The JDK nags about setSecurityManager on every start; that is expected, so keep the log readable.
        const text = String(d).split('\n').filter((l) => l.trim() && !/^WARNING: |^AppletHost( \(file:|$)|maintainers of$/.test(l)).join('\n');
        if (text) console.error(`[java ${g.key}] ${text}`);
      });
      proc.on('error', (e) => resolve({ error: e.code === 'ENOENT'
        ? 'Java was not found. Install a JDK/JRE (e.g. "sudo apt install openjdk-21-jre") or set JAVA_BROWSER_JAVA.'
        : String(e) }));
      proc.on('exit', () => resolve({ error: 'The Java process exited during start-up.\n' + startupLog.slice(-400) }));
      setTimeout(() => resolve({ error: 'Timed out starting Java.' }), 30000);
    });

    proc.on('exit', () => {
      g.dead = true;
      for (const rec of [...g.applets.values()]) {
        rec.dead = true;
        this.applets.delete(rec.id);
        this.onEvent(rec.owner, rec.id, { type: 'exit' });
      }
      g.applets.clear();
      this._cleanupGroup(g);
    });

    const info = await ready;
    if (info.error) return fail(info.error);
    g.port = Number(info.port);
    g.sandboxed = info.sandbox === 'true';
    return {};
  }

  _dispatch(g, evt) {
    if (!evt.a) { this.onEvent(null, null, evt); return; } // host-wide events (cookies)
    const rec = [...g.applets.values()].find((r) => r.hostId === evt.a);
    if (rec) this.onEvent(rec.owner, rec.id, evt);
  }

  async start(owner, spec) {
    const g = await this._group(spec);
    if (g.error) return { error: g.error };
    if (g.dead) { this.groups.delete(g.key); return this.start(owner, spec); }
    clearTimeout(g.idleTimer);

    const lines = [];
    for (const k of ['documentbase', 'codebase', 'code', 'archive', 'object', 'width', 'height', 'name', 'cookies']) {
      if (spec[k] !== undefined && spec[k] !== '') lines.push(`${k}=${esc(String(spec[k]), false)}`);
    }
    for (const [k, v] of Object.entries(spec.params || {})) lines.push(`param.${esc(k, true)}=${esc(String(v), false)}`);

    let hostId;
    try {
      const r = await fetch(`http://127.0.0.1:${g.port}/start?token=${g.token}`, { method: 'POST', body: lines.join('\n') });
      const text = await r.text();
      if (!r.ok) return { error: 'The applet host rejected the request: ' + text };
      hostId = Number(text.replace('id=', ''));
    } catch (e) {
      return { error: 'Could not reach the Java process: ' + e.message };
    }
    const id = crypto.randomBytes(8).toString('hex');
    const rec = { id, hostId, owner, group: g, frame: spec.frame, dead: false };
    this.applets.set(id, rec);
    g.applets.set(id, rec);
    return { id, sandboxed: g.sandboxed, render: 'robot' };
  }

  _get(id, owner) {
    const a = this.applets.get(id);
    return a && !a.dead && a.owner === owner ? a : null;
  }

  async frame(id, owner, seq) {
    const a = this._get(id, owner);
    if (!a) return { gone: true };
    try {
      const r = await fetch(`http://127.0.0.1:${a.group.port}/frame?id=${a.hostId}&seq=${seq | 0}&token=${a.group.token}`,
        { signal: AbortSignal.timeout(5000) });
      if (r.status === 204) return null;
      if (r.status !== 200) return { gone: true };
      return { seq: Number(r.headers.get('x-seq')), data: new Uint8Array(await r.arrayBuffer()) };
    } catch {
      return this._get(id, owner) ? null : { gone: true };
    }
  }

  input(id, owner, text) {
    const a = this._get(id, owner);
    if (!a || typeof text !== 'string' || text.length > 20000) return;
    fetch(`http://127.0.0.1:${a.group.port}/input?id=${a.hostId}&token=${a.group.token}`, { method: 'POST', body: text }).catch(() => {});
  }

  /** Destroys one applet. The JVM stays up (it holds state shared with the next applet) until idle. */
  stop(id) {
    const a = this.applets.get(id);
    if (!a) return;
    a.dead = true;
    this.applets.delete(id);
    const g = a.group;
    g.applets.delete(id);
    if (!g.dead && g.port) {
      fetch(`http://127.0.0.1:${g.port}/stop?id=${a.hostId}&token=${g.token}`, { method: 'POST' }).catch(() => {});
    }
    if (!g.applets.size && !g.dead) {
      clearTimeout(g.idleTimer);
      g.idleTimer = setTimeout(() => this._killGroup(g), IDLE_MS);
      g.idleTimer.unref();
    }
  }

  stopFor(owner) {
    for (const a of [...this.applets.values()]) if (a.owner === owner) this.stop(a.id);
  }

  _killGroup(g) {
    g.dead = true;
    clearTimeout(g.idleTimer);
    if (g.proc) { try { g.proc.kill('SIGKILL'); } catch { /* ignore */ } }
    this._cleanupGroup(g);
  }

  _cleanupGroup(g) {
    if (g.xvfb) { try { g.xvfb.proc.removeAllListeners('exit'); g.xvfb.proc.kill(); } catch { /* ignore */ } g.xvfb = null; }
    if (g.dir) { try { fs.rmSync(g.dir, { recursive: true, force: true }); } catch { /* ignore */ } g.dir = null; }
    if (this.groups.get(g.key) === g) this.groups.delete(g.key);
  }

  stopAll() {
    for (const g of [...this.groups.values()]) this._killGroup(g);
    this.applets.clear();
  }
}

module.exports = { AppletManager, esc };
