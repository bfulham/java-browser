# Java Browser

A small Linux browser for visiting old web pages that embed **Java applets**
(`<applet>`, `<object classid="clsid:8AD9C840-…">`, `<embed type="application/x-java-applet">`) –
the kind of thing browsers stopped supporting around 2015–2017.

Modern browsers dropped the NPAPI plug-in interface Java used, and JDK 11+ removed `appletviewer`.
This project brings applets back without any plug-in:

```
 Electron browser (tabs, URL bar)             one per server (shared by its applets)
┌──────────────────────────────────┐        ┌───────────────────────────────────┐
│ page  ──►  <canvas> placeholder  │ frames │ Xvfb (private virtual display)    │
│  preload.js finds applet tags,   │◄───────│  └─ JVM running AppletHost:       │
│  click-to-play, forwards mouse   │ input  │     • loads the jar/classes       │
│  & keyboard                      │───────►│     • AppletStub/AppletContext    │
└──────────────────────────────────┘        │     • applet sandbox (Policy)     │
                                            └───────────────────────────────────┘
```

* **`host/AppletHost.java`** – an `appletviewer` replacement that works on any modern JDK (it only uses
  `java.applet`, which is deprecated for removal; on a JDK where it is gone the host cannot run). It runs the applet's real AWT window on a private
  Xvfb, screenshots it with `java.awt.Robot` and injects input the same way, so native AWT widgets
  (Button, TextField, Choice…), Swing, threads, `showStatus`, `showDocument`, parameters and `getImage`
  all behave like they did.
* **`src/`** – the Electron shell. `preload.js` rewrites applet tags, `applets.js` manages the JVMs.

## Install & run

You need Node 18+ (Electron is pinned to 33.x so it installs on Node 18), a JDK (17 or 21 recommended) and Xvfb:

```bash
sudo apt install openjdk-21-jdk xvfb      # Debian/Ubuntu; use your distro's equivalents
git clone <this repo> && cd java-browser
bin/java-browser                          # installs Electron and compiles the host on first run
bin/java-browser https://example.com/old-applet-page.html
```

The home page links to a demo with the same applet written as `<applet>`, `<object>`+`<embed>` and
a bare `<embed>`, plus a sandbox probe. Keys: `Ctrl+T` new tab, `Ctrl+W` close, `Ctrl+L` address,
`Ctrl+R`/`F5` reload, `Alt+←/→` history, `F12` devtools.

## Security model — please read

Applets are untrusted code from the 2000s. Several things limit the damage:

* **Click to play.** Nothing runs until you click *Run applet* (or tick "Always run applets on this
  site", remembered per origin).
* **Applet sandbox.** The host installs a Java `Policy` + `SecurityManager` that reproduces the classic
  unsigned-applet rules: no file access, no process execution, no `System.exit`, almost no system
  properties, and sockets only back to the host the applet was loaded from. The tests verify each of these.
* **Process isolation.** Applets run in a separate JVM on a private virtual display, never in the browser. Like the
  old plug-in, all applets from one server share a JVM and class loader, because real applets keep state (a
  login, a session) in static fields and expect the next page's applets to see it. Different servers never
  share a JVM. The JVM is stopped 30 minutes after its last applet goes away, or when you quit. The control port
  is bound to loopback and needs a random token; pages cannot talk to it directly.
* A web page cannot make the browser load applet code from `file://`.

Caveats:

* The Java `SecurityManager` is deprecated and was **removed in JDK 24**. On a newer JDK the host
  still runs but *unsandboxed*, and the applet box shows an "unsandboxed" badge. Use JDK 17 or 21.
* Signed applets that ask for full permissions are **not** granted them; they get the sandbox (so
  they may fail). That is intentional.
* Chromium's own process sandbox is disabled when you run as root (`--no-sandbox`). Don't browse as root.

## Known limitations

* No JavaScript ↔ applet bridge (LiveConnect): pages that call applet methods from JS won't work.
* Only Java. Flash, Silverlight and ActiveX are not handled.
* Very old servers using SSLv3/TLS 1.0 are refused by both Chromium and Java; use their `http://` address.
* Applets using removed JDK internals (`sun.*`) or that need a specific old JRE bug may not run.
* Audio, applet-opened extra windows/dialogs (not visible inside the applet area) and the clipboard are unsupported.
* Linux only (needs Xvfb).

## Tests

```bash
npm run build        # compile host + demo applets
npm run test:host    # AppletHost directly: rendering, native widgets, input, sandbox  (needs Xvfb)
npm run test:e2e     # drives the real Electron browser on a virtual display via Playwright
```
(`test:e2e` expects Playwright to be resolvable: `npm i -g playwright` or add it as a dev dependency.)
