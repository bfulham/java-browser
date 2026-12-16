// Shared helpers for the tests: static file server, Xvfb, and launching the applet host.
const http = require('http');
const fs = require('fs');
const os = require('os');
const path = require('path');
const crypto = require('crypto');
const { spawn } = require('child_process');

const ROOT = path.join(__dirname, '..');

function staticServer(dir) {
  const types = { '.html': 'text/html', '.jar': 'application/java-archive', '.class': 'application/java-vm' };
  const server = http.createServer((req, res) => {
    if (req.url === '/whoami') { res.writeHead(200, { 'Content-Type': 'text/plain', 'Set-Cookie': 'fresh=1; Path=/' }); return res.end(req.headers.cookie || 'none'); }
    const p = path.join(dir, decodeURIComponent(req.url.split('?')[0]));
    if (!p.startsWith(dir) || !fs.existsSync(p) || fs.statSync(p).isDirectory()) { res.writeHead(404); return res.end(); }
    res.writeHead(200, { 'Content-Type': types[path.extname(p)] || 'application/octet-stream' });
    fs.createReadStream(p).pipe(res);
  });
  return new Promise((r) => server.listen(0, '127.0.0.1', () => r({ server, port: server.address().port })));
}

function startXvfb(w = 800, h = 600) {
  return new Promise((resolve, reject) => {
    const p = spawn('Xvfb', ['-displayfd', '3', '-screen', '0', `${w}x${h}x24`, '-nolisten', 'tcp'], { stdio: ['ignore', 'ignore', 'inherit', 'pipe'] });
    let buf = '';
    p.stdio[3].on('data', (d) => { buf += d; if (buf.includes('\n')) resolve({ proc: p, display: ':' + buf.trim() }); });
    p.on('error', reject);
    p.on('exit', (c) => reject(new Error('Xvfb exited ' + c)));
  });
}

/**
 * Starts one AppletHost JVM (for the codebase in props) and launches the applet described by props into it.
 * Returns a handle; h.launch(more) starts further applets in the same JVM, like a second page would.
 */
function startHost(props, display) {
  const token = crypto.randomBytes(8).toString('hex');
  const file = path.join(fs.mkdtempSync(path.join(os.tmpdir(), 'jb-test-')), 'host.properties');
  const codebase = new URL(props.codebase, props.documentbase).href;
  fs.writeFileSync(file, [`token=${token}`, `codebase=${codebase}`, `cookies=${props.cookies || ''}`, 'screenw=2048', 'screenh=1536'].join('\n'));
  const proc = spawn('java', ['-Djava.security.manager=allow', '-cp', path.join(ROOT, 'build/host'), 'AppletHost', file],
    { env: { ...process.env, DISPLAY: display }, stdio: ['ignore', 'pipe', 'pipe'] });
  const out = [];
  const events = [];
  let ready;
  const readyP = new Promise((res, rej) => { ready = res; setTimeout(() => rej(new Error('host not ready\n' + out.join('\n'))), 20000); });
  let buf = '';
  proc.stdout.on('data', (d) => {
    buf += d;
    let i;
    while ((i = buf.indexOf('\n')) >= 0) {
      const line = buf.slice(0, i); buf = buf.slice(i + 1);
      out.push(line);
      if (line.startsWith('READY ')) ready(Object.fromEntries(line.slice(6).split(' ').map((kv) => kv.split('='))));
      if (line.startsWith('EVT ')) events.push(JSON.parse(line.slice(4)));
    }
  });
  proc.stderr.on('data', (d) => out.push('[stderr] ' + d.toString().trim()));
  return readyP.then(async (info) => {
    const h = {
      proc, out, events, token, port: info.port, info, id: null,
      // url(path, id): id defaults to the first applet launched
      url: (p, id) => `http://127.0.0.1:${info.port}${p}${p.includes('?') ? '&' : '?'}id=${id ?? h.id}&token=${token}`,
      async launch(more) {
        const lines = [];
        for (const [k, v] of Object.entries({ ...props, ...more })) lines.push(`${k}=${String(v).replace(/\\/g, '\\\\').replace(/\n/g, ' ')}`);
        const r = await fetch(`http://127.0.0.1:${info.port}/start?token=${token}`, { method: 'POST', body: lines.join('\n') });
        return Number((await r.text()).replace('id=', ''));
      },
    };
    h.id = await h.launch({});
    return h;
  });
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
async function waitFor(fn, ms = 8000, step = 100) {
  const end = Date.now() + ms;
  for (;;) {
    const v = await fn();
    if (v) return v;
    if (Date.now() > end) throw new Error('timed out waiting for condition');
    await sleep(step);
  }
}

module.exports = { ROOT, staticServer, startXvfb, startHost, sleep, waitFor };
