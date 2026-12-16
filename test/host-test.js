// Exercises AppletHost directly: loading from http (jar + classes), rendering, native AWT widgets,
// mouse + keyboard input, and the sandbox.
const fs = require('fs');
const path = require('path');
const assert = require('assert');
const { ROOT, staticServer, startXvfb, startHost, sleep, waitFor } = require('./lib');

const results = [];
async function check(name, fn) {
  try { await fn(); results.push(['ok', name]); console.log('  ok   ' + name); }
  catch (e) { results.push(['FAIL', name]); console.log('  FAIL ' + name + '\n       ' + String(e.message).split('\n').join('\n       ')); }
}

async function frame(host, since = 0, id) {
  const r = await fetch(host.url(`/frame?seq=${since}`, id));
  return { status: r.status, seq: Number(r.headers.get('x-seq')), buf: Buffer.from(await r.arrayBuffer()) };
}
const input = (host, text, id) => fetch(host.url('/input', id), { method: 'POST', body: text });

(async () => {
  const { server, port } = await staticServer(path.join(ROOT, 'demo'));
  const xvfb = await startXvfb();
  const hosts = [];
  const base = `http://127.0.0.1:${port}/`;
  try {
    console.log('DemoApplet from a jar over http');
    const h = await startHost({
      documentbase: base + 'index.html', codebase: 'applets/', code: 'DemoApplet.class', archive: 'demo.jar',
      width: 300, height: 160, 'param.message': 'Hello param',
    }, xvfb.display);
    hosts.push(h);

    await check('host reports ready, sandboxed, robot mode', async () => {
      assert.strictEqual(h.info.sandbox, 'true');
      assert.strictEqual(h.info.render, 'robot');
    });
    let f1;
    await check('serves a PNG frame', async () => {
      f1 = await waitFor(async () => { const f = await frame(h, 0); return f.status === 200 && f; });
      assert.strictEqual(f1.buf.slice(1, 4).toString(), 'PNG');
    });
    await check('rejects requests without the token', async () => {
      const r = await fetch(`http://127.0.0.1:${h.port}/frame?id=${h.id}&seq=0`);
      assert.strictEqual(r.status, 403);
    });
    await check('animation produces newer frames', async () => {
      const f2 = await waitFor(async () => { const f = await frame(h, f1.seq); return f.status === 200 && f; });
      assert.ok(f2.seq > f1.seq);
    });
    await check('native AWT Button click reaches the applet', async () => {
      await input(h, 'move 50 114\ndown 50 114 0\nup 50 114 0');
      await waitFor(() => h.out.some((l) => l.startsWith('CLICK 1')));
    });
    await check('keyboard typing into a native TextField', async () => {
      await input(h, 'move 150 114\ndown 150 114 0\nup 150 114 0');
      await sleep(200);
      await input(h, 'keydown ControlLeft ctrl\nkeydown KeyA a\nkeyup KeyA a\nkeyup ControlLeft ctrl'); // select all (emacs-style a may just go home)
      await input(h, 'keydown KeyZ z\nkeyup KeyZ z\nkeydown KeyQ q\nkeyup KeyQ q');
      await sleep(200);
      await input(h, 'move 50 114\ndown 50 114 0\nup 50 114 0');
      const line = await waitFor(() => h.out.find((l) => l.startsWith('CLICK 2')));
      assert.ok(/text=.*zq/.test(line), 'expected typed text "zq" in: ' + line);
    });
    await check('a later frame shows the rendered applet (saved to build/ for inspection)', async () => {
      const f = await frame(h, 0);
      assert.ok(f.buf.length > 2000, 'frame looks blank: ' + f.buf.length + ' bytes');
      fs.writeFileSync(path.join(ROOT, 'build', 'host-test-frame.png'), f.buf);
    });
    await check('showStatus is forwarded as an event', async () => {
      await waitFor(() => h.events.some((e) => e.type === 'status' && /Button pressed/.test(e.message)));
    });

    console.log('Sharing one JVM between applets (the old plug-in model)');
    await check('first applet sees the static counter at 1', async () => assert.ok(h.out.includes('INIT 1')));
    let second;
    await check('a second applet launched later shares statics with the first (INIT 2, not INIT 1)', async () => {
      second = await h.launch({ width: 200, height: 160, 'param.message': 'second' });
      assert.notStrictEqual(second, h.id);
      await waitFor(() => h.out.includes('INIT 2'));
    });
    await check('both applets render independently with non-overlapping windows', async () => {
      const a = await waitFor(async () => { const f = await frame(h, 0, h.id); return f.status === 200 && f; });
      const b = await waitFor(async () => { const f = await frame(h, 0, second); return f.status === 200 && f; });
      assert.ok(a.buf.length > 1000 && b.buf.length > 1000);
      assert.notDeepStrictEqual(a.buf, b.buf);
    });
    await check('input goes to the right applet (click second applet\'s button)', async () => {
      const before = h.out.filter((l) => l.startsWith('CLICK')).length;
      await input(h, 'move 50 114\ndown 50 114 0\nup 50 114 0', second);
      await waitFor(() => h.out.filter((l) => l.startsWith('CLICK')).length === before + 1);
    });
    await check('destroying the first applet calls destroy() and stops serving it', async () => {
      await fetch(h.url('/stop', h.id), { method: 'POST' });
      await waitFor(() => h.out.includes('DESTROY'));
      assert.strictEqual((await frame(h, 0, h.id)).status, 410);
    });
    await check('the JVM survives and keeps shared state: a third applet is INIT 3', async () => {
      const third = await h.launch({ 'param.message': 'third' });
      await waitFor(() => h.out.includes('INIT 3'));
      assert.strictEqual((await waitFor(async () => { const f = await frame(h, 0, third); return f.status === 200 && f; })).status, 200);
    });

    console.log('Sandbox');
    const p = await startHost({
      documentbase: base + 'index.html', codebase: 'applets/', code: 'SandboxProbe', width: 300, height: 140, cookies: 'sid=abc; theme=dark',
    }, xvfb.display);
    hosts.push(p);
    await waitFor(() => p.out.filter((l) => l.startsWith('PROBE ')).length >= 11);
    const probe = Object.fromEntries(p.out.filter((l) => l.startsWith('PROBE ')).map((l) => l.slice(6).split(/: (?=[^:]*$)/)));
    for (const [what, want] of Object.entries({
      'read user.home': 'blocked', 'read java.version': 'ALLOWED', 'read /etc/passwd': 'blocked', 'write /tmp/x': 'blocked',
      exec: 'blocked', 'getImage from codebase': 'ALLOWED', 'getImage elsewhere': 'blocked', 'System.exit': 'blocked', 'connect elsewhere': 'blocked', 'connect codebase': 'ALLOWED',
    })) {
      await check(`${what} -> ${want}`, async () => assert.strictEqual(probe[what], want));
    }
    await check('browser cookies are sent on the applet\'s requests to its own server', async () => assert.deepStrictEqual(String(probe['cookie sent']).split('; ').sort(), ['sid=abc', 'theme=dark']));
    await check('Set-Cookie from the server is reported back to the browser', async () => assert.ok(p.events.some((e) => e.type === 'setcookie' && /^fresh=1/.test(e.message))));
    await check('applet could not escape to the filesystem', async () => assert.ok(!fs.existsSync('/tmp/applet-escape')));

    console.log('Failure handling');
    const bad = await startHost({ documentbase: base + 'index.html', codebase: 'applets/', code: 'NoSuchApplet', width: 300, height: 100 }, xvfb.display);
    hosts.push(bad);
    await check('missing class yields an error event and an error frame', async () => {
      await waitFor(() => bad.events.some((e) => e.type === 'error' && /NoSuchApplet/.test(e.message)));
      const f = await waitFor(async () => { const r = await frame(bad, 0); return r.status === 200 && r; });
      assert.strictEqual(f.buf.slice(1, 4).toString(), 'PNG');
    });
  } finally {
    for (const h of hosts) h.proc.kill('SIGKILL');
    xvfb.proc.removeAllListeners('exit'); xvfb.proc.kill();
    server.close();
  }
  const failed = results.filter((r) => r[0] !== 'ok').length;
  console.log(`\n${results.length - failed}/${results.length} passed`);
  process.exit(failed ? 1 : 0);
})().catch((e) => { console.error(e); process.exit(1); });
