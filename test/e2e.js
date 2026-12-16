// End-to-end: launches the real Electron browser on a virtual display, loads the demo page over http,
// clicks "Run applet", drives a native AWT button *through the page canvas*, and checks the result.
const path = require('path');
const fs = require('fs');
const assert = require('assert');
const { spawn, execSync } = require('child_process');
const { ROOT, staticServer, startXvfb, sleep, waitFor } = require('./lib');
const { chromium } = require('playwright');

const results = [];
async function check(name, fn) {
  try { await fn(); results.push(1); console.log('  ok   ' + name); }
  catch (e) { results.push(0); console.log('  FAIL ' + name + '\n       ' + String(e.message).split('\n').join('\n       ')); }
}
const javaProcs = () => { try { return execSync("pgrep -fc '[A]ppletHost'", { encoding: 'utf8' }).trim() | 0; } catch { return 0; } };

(async () => {
  const { server, port } = await staticServer(path.join(ROOT, 'demo'));
  const xvfb = await startXvfb(1400, 1000);
  const userData = fs.mkdtempSync('/tmp/jb-e2e-');
  const electron = require(path.join(ROOT, 'node_modules/electron'));
  const app = spawn(electron, [ROOT, '--no-sandbox', `--user-data-dir=${userData}`, `http://127.0.0.1:${port}/index.html`], {
    env: { ...process.env, DISPLAY: xvfb.display, JAVA_BROWSER_DEBUG_PORT: '9339' },
    stdio: ['ignore', 'pipe', 'pipe'],
  });
  let log = '';
  app.stdout.on('data', (d) => (log += d));
  app.stderr.on('data', (d) => (log += d));
  let browser;
  try {
    browser = await waitFor(async () => { try { return await chromium.connectOverCDP('http://127.0.0.1:9339'); } catch { return null; } }, 30000, 500);
    const pages = () => browser.contexts().flatMap((c) => c.pages());
    const find = (re) => pages().find((p) => re.test(p.url()));
    const page = await waitFor(() => find(/index\.html/), 15000);
    const chrome = await waitFor(() => find(/chrome\.html/), 15000);

    console.log('Page scanning');
    await page.waitForSelector('[data-java-applet]');
    await check('finds all four applet tags (applet, object+embed, embed, probe) and swaps them out', async () => {
      assert.strictEqual(await page.locator('[data-java-applet]').count(), 4);
      assert.strictEqual(await page.locator('applet, object, embed').count(), 0, 'original tags should be gone');
    });
    await check('object tag: applet codebase comes from <param>, not the java.sun.com cab', async () => {
      const codes = await page.locator('[data-java-applet]').evaluateAll((els) => els.map((e) => e.getAttribute('data-java-applet')));
      assert.deepStrictEqual(codes, ['DemoApplet.class', 'DemoApplet', 'DemoApplet', 'SandboxProbe']);
    });
    await check('click-to-play: no JVM is started until asked', async () => assert.strictEqual(javaProcs(), 0));

    console.log('Running an applet');
    const host = page.locator('[data-java-applet]').first();
    const box = await host.boundingBox();
    assert.ok(box && box.width === 300 && box.height === 160, 'placeholder size ' + JSON.stringify(box));
    await page.screenshot({ path: path.join(ROOT, 'build', 'e2e-before.png') });
    await page.mouse.click(box.x + box.width / 2, box.y + box.height / 2 + 12); // "Run applet"
    await check('clicking Run applet starts exactly one JVM', async () => {
      await waitFor(() => javaProcs() >= 1, 20000);
      await sleep(500);
      assert.strictEqual(javaProcs(), 1);
    });
    await sleep(2500);
    await host.scrollIntoViewIfNeeded();
    await page.screenshot({ path: path.join(ROOT, 'build', 'e2e-running.png') });

    await check('mouse click on the canvas presses the native AWT button and showStatus reaches the toolbar', async () => {
      const b = await host.boundingBox();
      await page.mouse.move(b.x + 50, b.y + 114);
      await page.mouse.down();
      await page.mouse.up();
      await waitFor(async () => /Button pressed 1 times/.test(await chrome.locator('#status').textContent()), 8000);
    });
    await check('typing on the canvas goes to the AWT TextField', async () => {
      const b = await host.boundingBox();
      await page.mouse.click(b.x + 150, b.y + 114);
      await page.keyboard.type('ok');
      await sleep(300);
      await page.mouse.click(b.x + 50, b.y + 114);
      await waitFor(async () => /Button pressed 2 times/.test(await chrome.locator('#status').textContent()), 8000);
    });
    await page.screenshot({ path: path.join(ROOT, 'build', 'e2e-after.png') });

    console.log('Lifecycle');
    await check('navigating away destroys the applet but keeps its JVM (shared state survives pages)', async () => {
      await page.goto(`http://127.0.0.1:${port}/nothing.html`).catch(() => {});
      await waitFor(() => /DESTROY/.test(log), 8000);
      assert.strictEqual(javaProcs(), 1);
    });
    await check('coming back and running the applet again reuses that JVM (INIT 2)', async () => {
      await page.goto(`http://127.0.0.1:${port}/index.html`);
      await page.waitForSelector('[data-java-applet]');
      const b = await page.locator('[data-java-applet]').first().boundingBox();
      await page.mouse.click(b.x + b.width / 2, b.y + b.height / 2 + 12);
      await waitFor(() => /INIT 2/.test(log), 15000);
      assert.strictEqual(javaProcs(), 1);
    });
  } finally {
    if (browser) await browser.close().catch(() => {});
    app.kill();
    await sleep(1500);
    if (javaProcs() !== 0) { results.push(0); console.log('  FAIL quitting the browser leaves a Java process behind'); }
    else { results.push(1); console.log('  ok   quitting the browser stops the Java host'); }
    xvfb.proc.removeAllListeners('exit'); xvfb.proc.kill();
    server.close();
  }
  const bad = results.filter((r) => !r).length;
  console.log(`\n${results.length - bad}/${results.length} passed`);
  if (bad) console.log('--- browser log ---\n' + log.split('\n').filter((l) => !/xkb|Warning|dbus|gpu|ERROR:/i.test(l)).slice(-25).join('\n'));
  process.exit(bad ? 1 : 0);
})().catch((e) => { console.error(e); process.exit(1); });
