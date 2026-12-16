// Manages applet host JVMs: one JVM and one private virtual X display (Xvfb) per applet.
'use strict';
const { spawn } = require('child_process');
const crypto = require('crypto');
const fs = require('fs');
const os = require('os');
const path = require('path');

const HOST_DIR = path.join(__dirname, '..', 'build', 'host');

/** Escape a string for java.util.Properties.load(InputStream), which reads ISO-8859-1. */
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
function startXvfb(width, height) {
  return new Promise((resolve, reject) => {
    const w = Math.max(width + 8, 64);
    const h = Math.max(height + 8, 64);
    const proc = spawn('Xvfb', ['-displayfd', '3', '-screen', '0', `${w}x${h}x24`, '-nolisten', 'tcp'],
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

class AppletManager {
  /** @param {(ownerId:number, appletId:string, evt:object)=>void} onEvent */
  constructor(onEvent) {
    this.onEvent = onEvent;
    this.applets = new Map();
  }

  async start(owner, spec) {
    const id = crypto.randomBytes(8).toString('hex');
    const token = crypto.randomBytes(16).toString('hex');
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'java-browser-'));
    const lines = [`token=${token}`];
    for (const k of ['documentbase', 'codebase', 'code', 'archive', 'object', 'width', 'height', 'name', 'cookies', 'debug']) {
      if (spec[k] !== undefined && spec[k] !== '') lines.push(`${k}=${esc(String(spec[k]), false)}`);
    }
    for (const [k, v] of Object.entries(spec.params || {})) lines.push(`param.${esc(k, true)}=${esc(String(v), false)}`);

    // Every applet gets its own private virtual display, so its real AWT window can be captured faithfully.
    let xvfb;
    try {
      xvfb = await startXvfb(spec.width, spec.height);
    } catch (e) {
      fs.rmSync(dir, { recursive: true, force: true });
      return { error: e.code === 'ENOENT'
        ? 'Running applets needs Xvfb (a virtual display). Install it, e.g. "sudo apt install xvfb", and try again.'
        : 'Could not start the virtual display: ' + e.message };
    }
    const propsFile = path.join(dir, 'applet.properties');
    fs.writeFileSync(propsFile, lines.join('\n'), { mode: 0o600 });

    const proc = spawn(javaCommand(), [
      '-Djava.security.manager=allow', '-Xmx256m', '-Djava.awt.headless=false',
      '-cp', HOST_DIR, 'AppletHost', propsFile,
    ], { env: { ...process.env, DISPLAY: xvfb.display }, stdio: ['ignore', 'pipe', 'pipe'] });

    const rec = { id, owner, token, proc, xvfb, dir, port: 0, frame: spec.frame, dead: false };
    this.applets.set(id, rec);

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
            try { this.onEvent(owner, id, JSON.parse(line.slice(4))); } catch { /* ignore */ }
          } else {
            console.log(`[applet ${id.slice(0, 4)}] ${line}`);
          }
        }
      });
      proc.stderr.on('data', (d) => {
        startupLog += d;
        // The JDK nags about setSecurityManager on every start; that is expected, so keep the log readable.
        const text = String(d).split('\n').filter((l) => l.trim() && !/^WARNING: |^AppletHost( \(file:|$)|maintainers of$/.test(l)).join('\n');
        if (text) console.error(`[applet ${id.slice(0, 4)}] ${text}`);
      });
      proc.on('error', (e) => resolve({ error: e.code === 'ENOENT'
        ? 'Java was not found. Install a JDK/JRE (e.g. "sudo apt install openjdk-21-jre") or set JAVA_BROWSER_JAVA.'
        : String(e) }));
      proc.on('exit', () => resolve({ error: 'The Java process exited during start-up.\n' + startupLog.slice(-400) }));
      setTimeout(() => resolve({ error: 'Timed out starting Java.' }), 30000);
    });

    proc.on('exit', () => {
      rec.dead = true;
      this._cleanup(rec);
      this.onEvent(owner, id, { type: 'exit' });
    });

    const info = await ready;
    if (info.error) { this.stop(id); return { error: info.error }; }
    rec.port = Number(info.port);
    return { id, sandboxed: info.sandbox === 'true', render: info.render };
  }

  _cleanup(rec) {
    if (rec.xvfb) { try { rec.xvfb.proc.removeAllListeners('exit'); rec.xvfb.proc.kill(); } catch { /* ignore */ } rec.xvfb = null; }
    try { fs.rmSync(rec.dir, { recursive: true, force: true }); } catch { /* ignore */ }
    this.applets.delete(rec.id);
  }

  _get(id, owner) {
    const a = this.applets.get(id);
    return a && !a.dead && a.owner === owner ? a : null;
  }

  async frame(id, owner, seq) {
    const a = this._get(id, owner);
    if (!a) return { gone: true };
    try {
      const r = await fetch(`http://127.0.0.1:${a.port}/frame?seq=${seq | 0}&token=${a.token}`, { signal: AbortSignal.timeout(5000) });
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
    fetch(`http://127.0.0.1:${a.port}/input?token=${a.token}`, { method: 'POST', body: text }).catch(() => {});
  }

  stop(id) {
    const a = this.applets.get(id);
    if (!a) return;
    a.dead = true;
    try { a.proc.kill('SIGKILL'); } catch { /* ignore */ }
    this._cleanup(a);
  }

  stopFor(owner) {
    for (const a of [...this.applets.values()]) if (a.owner === owner) this.stop(a.id);
  }

  stopAll() {
    for (const id of [...this.applets.keys()]) this.stop(id);
  }
}

module.exports = { AppletManager, esc };
