import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.applet.Applet;
import java.applet.AppletContext;
import java.applet.AppletStub;
import java.applet.AudioClip;
import java.awt.Color;
import java.awt.EventQueue;
import java.awt.FontMetrics;
import java.awt.Frame;
import java.awt.Graphics2D;
import java.awt.Image;
import java.awt.Point;
import java.awt.RenderingHints;
import java.awt.Rectangle;
import java.awt.Robot;
import java.awt.Toolkit;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseEvent;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.security.CodeSource;
import java.security.Permission;
import java.security.Permissions;
import java.security.Policy;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.Executors;
import javax.imageio.ImageIO;

/**
 * AppletHost: a stand-in for the long gone "appletviewer" / NPAPI Java plug-in.
 *
 * It loads one applet (given by a .properties file), runs it inside a sandbox that
 * mimics the classic applet security model, and exposes the rendered output and
 * input over a tiny loopback-only HTTP API so that the browser can embed it in a page:
 *
 *   GET  /frame?seq=N&token=T   long-poll for a PNG newer than N (204 if none)
 *   POST /input?token=T         newline separated input commands (see handleInput)
 *   POST /stop?token=T          shut down
 *
 * Lines on stdout starting with "READY " or "EVT " are consumed by the browser.
 *
 * Rendering: the applet's real AWT window is shown on the X display named by $DISPLAY (the browser gives
 * every applet its own private Xvfb) and captured with java.awt.Robot; input is injected with Robot.
 * Heavyweight AWT widgets (Button, TextField, Choice ...) therefore work exactly as they did in 2010.
 */
public final class AppletHost {

    // ------------------------------------------------------------------ state
    private final Properties cfg;
    private final String token;
    private int width;
    private int height;

    private final Object frameLock = new Object();
    private byte[] latestPng = new byte[0];
    private int seq = 0;
    private volatile boolean stopping = false;
    private volatile boolean failed = false;

    private Frame frame;
    private Applet applet;
    private Robot robot;
    private Properties params = new Properties();
    private URL documentBase;
    private URL codeBase;
    private boolean sandboxed = false;
    private final boolean debug;

    private AppletHost(Properties cfg) {
        this.cfg = cfg;
        this.token = cfg.getProperty("token", "");
        this.debug = "true".equals(cfg.getProperty("debug"));
        this.width = clamp(parseInt(cfg.getProperty("width"), 300), 1, 4096);
        this.height = clamp(parseInt(cfg.getProperty("height"), 150), 1, 4096);
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("usage: java AppletHost <config.properties>");
            System.exit(2);
        }
        Properties cfg = new Properties();
        try (InputStream in = new FileInputStream(args[0])) {
            cfg.load(in);
        }
        System.setProperty("java.awt.headless", "false");
        new AppletHost(cfg).run();
    }

    // ------------------------------------------------------------------ lifecycle
    private void run() throws Exception {
        for (String k : cfg.stringPropertyNames()) {
            if (k.startsWith("param.")) params.setProperty(k.substring(6).toLowerCase(Locale.ROOT), cfg.getProperty(k));
        }
        documentBase = new URL(cfg.getProperty("documentbase"));
        String cb = cfg.getProperty("codebase", "");
        codeBase = cb.isEmpty() ? new URL(documentBase, ".") : new URL(documentBase, cb);
        String cbs = codeBase.toExternalForm();
        if (!cbs.endsWith("/")) codeBase = new URL(cbs + "/");

        // Start the HTTP endpoint first so the browser can connect as soon as READY is printed.
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/frame", this::handleFrame);
        server.createContext("/input", this::handleInput);
        server.createContext("/stop", ex -> {
            reply(ex, 200, "text/plain", "bye".getBytes(StandardCharsets.UTF_8));
            shutdown();
        });
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "host-http");
            t.setDaemon(true);
            return t;
        }));
        server.start();

        try {
            frame = new Frame("applet");
            frame.setUndecorated(true);
            frame.setBackground(Color.WHITE);
            frame.setLayout(new java.awt.BorderLayout());
            robot = new Robot();
        } catch (Throwable t) {
            fail("Cannot open a display for the applet: " + t, t);
        }

        dbg("documentbase=" + documentBase + " codebase=" + codeBase + " code=" + cfg.getProperty("code")
                + " archive=" + cfg.getProperty("archive") + " size=" + width + "x" + height);
        dbg("params=" + params);
        dbg("cookie names sent to applet requests=" + cfg.getProperty("cookies", "").replaceAll("=[^;]*", ""));
        installCookies();
        if (!failed) {
            // Everything above this line is trusted host code. Install the sandbox before any applet byte is loaded.
            sandboxed = !"false".equals(cfg.getProperty("sandbox", "true")) && installSandbox();
        }

        System.out.println("READY port=" + server.getAddress().getPort() + " sandbox=" + sandboxed
                + " render=robot");
        System.out.flush();

        if (!failed) loadAndStartApplet();

        // Capture loop
        int lastHash = 0;
        boolean first = true;
        while (!stopping) {
            try {
                if (!failed) {
                    BufferedImage img = capture();
                    if (img != null) {
                        int h = Arrays.hashCode(((DataBufferInt) img.getRaster().getDataBuffer()).getData());
                        if (first || h != lastHash) {
                            first = false;
                            lastHash = h;
                            publish(img);
                        }
                    }
                }
                Thread.sleep(failed ? 250 : 45);
            } catch (InterruptedException e) {
                break;
            } catch (Throwable t) {
                // keep going; a failed capture should not kill the applet
                Thread.sleep(250);
            }
        }
    }

    private void shutdown() {
        stopping = true;
        synchronized (frameLock) { frameLock.notifyAll(); }
        new Thread(() -> {
            try {
                if (applet != null) {
                    applet.stop();
                    applet.destroy();
                }
            } catch (Throwable ignored) { }
            Runtime.getRuntime().halt(0);
        }, "shutdown").start();
    }

    // ------------------------------------------------------------------ loading
    private void loadAndStartApplet() {
        try {
            String code = cfg.getProperty("code", "").trim();
            if (code.isEmpty()) {
                if (!cfg.getProperty("object", "").isEmpty()) {
                    throw new IllegalArgumentException("Serialized applets (the 'object' attribute) are not supported");
                }
                throw new IllegalArgumentException("The applet tag has no 'code' attribute");
            }
            if (code.endsWith(".class")) code = code.substring(0, code.length() - 6);
            code = code.replace('/', '.');

            List<URL> urls = new ArrayList<>();
            String archive = cfg.getProperty("archive", "").trim();
            if (!archive.isEmpty()) {
                for (String a : archive.split("[,;\\s]+")) {
                    if (!a.isEmpty()) urls.add(new URL(codeBase, a));
                }
            }
            urls.add(codeBase);

            // Parent is the platform loader so applets can see the JDK but not this host's classes.
            URLClassLoader loader = new URLClassLoader(urls.toArray(new URL[0]), ClassLoader.getPlatformClassLoader()) {
                @Override public Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                    try {
                        return super.loadClass(name, resolve);
                    } catch (ClassNotFoundException e) {
                        dbg("class not found: " + name);
                        throw e;
                    }
                }
            };
            Class<?> cls = loader.loadClass(code);
            Object o = cls.getDeclaredConstructor().newInstance();
            if (!(o instanceof Applet)) throw new ClassCastException(code + " is not a java.applet.Applet");
            applet = (Applet) o;
            applet.setStub(new Stub());
            frame.add(applet, java.awt.BorderLayout.CENTER);
            frame.setSize(width, height);
            frame.setLocation(0, 0);
            frame.setVisible(true);
            Thread t = new Thread(() -> {
                try {
                    applet.setSize(width, height);
                    applet.init();
                    frame.validate();
                    applet.start();
                } catch (Throwable e) {
                    e.printStackTrace();
                    event("error", "Applet threw " + e);
                }
            }, "applet-init");
            t.start();
        } catch (Throwable e) {
            Throwable root = e;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            fail("Could not start applet: " + root, e);
        }
    }

    private void fail(String message, Throwable t) {
        failed = true;
        if (t != null) t.printStackTrace();
        event("error", message);
        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setColor(new Color(0xfff4f4));
        g.fillRect(0, 0, width, height);
        g.setColor(new Color(0xa00000));
        g.drawRect(0, 0, width - 1, height - 1);
        g.drawString("Applet failed to start", 8, 18);
        g.setColor(Color.DARK_GRAY);
        FontMetrics fm = g.getFontMetrics();
        int y = 36;
        StringBuilder line = new StringBuilder();
        for (String word : message.split(" ")) {
            if (fm.stringWidth(line + " " + word) > width - 16 && line.length() > 0) {
                g.drawString(line.toString(), 8, y);
                y += fm.getHeight();
                line.setLength(0);
            }
            if (line.length() > 0) line.append(' ');
            line.append(word);
        }
        g.drawString(line.toString(), 8, y);
        g.dispose();
        publish(img);
    }

    // ------------------------------------------------------------------ cookies
    private final Map<String, String> cookieJar = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * The old Java plug-in shared the browser's cookies, so applets stayed logged in. We mirror that: the browser
     * hands us its cookies for the applet's server, we attach them to Java's requests to that host only, and
     * anything the server sets is reported back so the browser's cookie store stays in sync.
     */
    private void installCookies() {
        for (String kv : cfg.getProperty("cookies", "").split(";")) {
            int eq = kv.indexOf('=');
            if (eq > 0) cookieJar.put(kv.substring(0, eq).trim(), kv.substring(eq + 1).trim());
        }
        final String host = codeBase.getHost();
        java.net.CookieHandler.setDefault(new java.net.CookieHandler() {
            @Override public Map<String, List<String>> get(java.net.URI uri, Map<String, List<String>> h) {
                dbg("http request " + uri + (cookieJar.isEmpty() ? " (no cookies)" : " (+" + cookieJar.size() + " cookies)"));
                if (cookieJar.isEmpty() || uri.getHost() == null || !uri.getHost().equalsIgnoreCase(host)) return Collections.emptyMap();
                StringBuilder sb = new StringBuilder();
                for (Map.Entry<String, String> e : cookieJar.entrySet()) {
                    if (sb.length() > 0) sb.append("; ");
                    sb.append(e.getKey()).append('=').append(e.getValue());
                }
                return Map.of("Cookie", List.of(sb.toString()));
            }
            @Override public void put(java.net.URI uri, Map<String, List<String>> headers) {
                if (uri.getHost() == null || !uri.getHost().equalsIgnoreCase(host)) return;
                for (Map.Entry<String, List<String>> e : headers.entrySet()) {
                    if (e.getKey() == null || !e.getKey().toLowerCase(Locale.ROOT).startsWith("set-cookie")) continue;
                    for (String raw : e.getValue()) {
                        String nv = raw.split(";", 2)[0];
                        int eq = nv.indexOf('=');
                        if (eq <= 0) continue;
                        String name = nv.substring(0, eq).trim();
                        if (raw.toLowerCase(Locale.ROOT).matches(".*;\\s*max-age=0.*")) cookieJar.remove(name);
                        else cookieJar.put(name, nv.substring(eq + 1).trim());
                        event("setcookie", raw, "url", uri.toString());
                    }
                }
            }
        });
    }

    // ------------------------------------------------------------------ sandbox
    /** Installs a policy approximating the classic applet sandbox. Returns false if the JVM no longer allows it. */
    private boolean installSandbox() {
        try {
            CodeSource self = AppletHost.class.getProtectionDomain().getCodeSource();
            String hostPath = self != null && self.getLocation() != null ? self.getLocation().getPath() : null;
            Policy.setPolicy(new AppletPolicy(hostPath, codeBase));
            System.setSecurityManager(new SecurityManager());
            return true;
        } catch (Throwable t) {
            System.err.println("[AppletHost] sandbox unavailable on this JVM: " + t);
            return false;
        }
    }

    private static final class AppletPolicy extends Policy {
        private static final Set<String> READABLE_PROPS = Set.of(
                "java.version", "java.vendor", "java.vendor.url", "java.class.version",
                "java.specification.version", "java.specification.vendor", "java.specification.name",
                "java.vm.version", "java.vm.vendor", "java.vm.name", "java.vm.specification.version",
                "java.vm.specification.vendor", "java.vm.specification.name",
                "os.name", "os.arch", "os.version", "file.separator", "path.separator", "line.separator");
        private static final Set<String> ALLOWED_RUNTIME = Set.of(
                "modifyThread", "modifyThreadGroup", "accessDeclaredMembers", "setContextClassLoader",
                "getStackTrace", "stopThread");
        private static final Set<String> ALLOWED_AWT = Set.of("showWindowWithoutWarningBanner");

        private final String hostPath;
        private final String codeHost;
        private final String fileBaseDir;

        AppletPolicy(String hostPath, URL codeBase) {
            this.hostPath = hostPath;
            this.codeHost = codeBase.getHost().toLowerCase(Locale.ROOT);
            this.fileBaseDir = "file".equals(codeBase.getProtocol()) ? codeBase.getPath() : null;
        }

        @Override
        public boolean implies(ProtectionDomain pd, Permission p) {
            CodeSource cs = pd.getCodeSource();
            URL loc = cs == null ? null : cs.getLocation();
            if (loc == null) return true;                       // boot classes
            String proto = loc.getProtocol();
            if ("jrt".equals(proto)) return true;               // JDK modules
            if ("file".equals(proto) && hostPath != null && loc.getPath().startsWith(hostPath)) return true; // this host
            return appletMay(p);
        }

        private boolean appletMay(Permission p) {
            String name = p.getName();
            String actions = p.getActions();
            if (p instanceof java.net.SocketPermission) {
                if (actions.contains("listen") || actions.contains("accept")) return false;
                String h = name;
                int colon = h.lastIndexOf(':');
                if (colon > 0 && h.indexOf(']') < colon) h = h.substring(0, colon);
                return !codeHost.isEmpty() && h.equalsIgnoreCase(codeHost);
            }
            if (p instanceof java.net.URLPermission) {
                // Toolkit.getImage(url), URLConnection etc.: same rule as sockets, only back to the codebase host.
                try {
                    java.net.URI u = new java.net.URI(name.split("\\s")[0]);
                    String sch = u.getScheme();
                    return ("http".equals(sch) || "https".equals(sch)) && !codeHost.isEmpty()
                            && codeHost.equalsIgnoreCase(u.getHost());
                } catch (Exception e) {
                    return false;
                }
            }
            if (p instanceof java.util.PropertyPermission) {
                return "read".equals(actions) && READABLE_PROPS.contains(name);
            }
            if (p instanceof java.io.FilePermission) {
                return fileBaseDir != null && actions.equals("read") && name.startsWith(fileBaseDir);
            }
            if (p instanceof RuntimePermission) return ALLOWED_RUNTIME.contains(name);
            if (p instanceof java.awt.AWTPermission) return ALLOWED_AWT.contains(name);
            if (p.getClass().getName().equals("javax.sound.sampled.AudioPermission")) return "play".equals(name);
            return false;
        }

        @Override public java.security.PermissionCollection getPermissions(CodeSource cs) { return new Permissions(); }
        @Override public java.security.PermissionCollection getPermissions(ProtectionDomain pd) { return new Permissions(); }
    }

    // ------------------------------------------------------------------ applet stub / context
    private final class Stub implements AppletStub {
        @Override public boolean isActive() { return true; }
        @Override public URL getDocumentBase() { return documentBase; }
        @Override public URL getCodeBase() { return codeBase; }
        @Override public String getParameter(String name) {
            return name == null ? null : params.getProperty(name.toLowerCase(Locale.ROOT));
        }
        @Override public AppletContext getAppletContext() { return context; }
        @Override public void appletResize(int w, int h) {
            width = clamp(w, 1, 4096);
            height = clamp(h, 1, 4096);
            EventQueue.invokeLater(() -> {
                frame.setSize(width, height);
                frame.validate();
            });
        }
    }

    private final Map<String, InputStream> streams = new HashMap<>();

    private final AppletContext context = new AppletContext() {
        @Override public AudioClip getAudioClip(URL url) { return Applet.newAudioClip(url); }
        @Override public Image getImage(URL url) { return Toolkit.getDefaultToolkit().getImage(url); }
        @Override public Applet getApplet(String name) { return applet; }
        @Override public Enumeration<Applet> getApplets() {
            return applet == null ? Collections.emptyEnumeration() : Collections.enumeration(List.of(applet));
        }
        @Override public void showDocument(URL url) { showDocument(url, "_self"); }
        @Override public void showDocument(URL url, String target) {
            event("showDocument", url.toExternalForm(), "target", target == null ? "_self" : target);
        }
        @Override public void showStatus(String status) { event("status", status == null ? "" : status); }
        @Override public void setStream(String key, InputStream stream) { synchronized (streams) { streams.put(key, stream); } }
        @Override public InputStream getStream(String key) { synchronized (streams) { return streams.get(key); } }
        @Override public Iterator<String> getStreamKeys() { synchronized (streams) { return new ArrayList<>(streams.keySet()).iterator(); } }
    };

    // ------------------------------------------------------------------ frames
    private BufferedImage capture() throws Exception {
        if (frame == null || !frame.isDisplayable()) return null;
        if (!frame.isShowing()) return null;
        Point p = frame.getLocationOnScreen();
        return toIntRgb(robot.createScreenCapture(new Rectangle(p.x, p.y, width, height)));
    }

    private static BufferedImage toIntRgb(BufferedImage src) {
        if (src.getType() == BufferedImage.TYPE_INT_RGB) return src;
        BufferedImage out = new BufferedImage(src.getWidth(), src.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.drawImage(src, 0, 0, null);
        g.dispose();
        return out;
    }

    private void publish(BufferedImage img) {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(16 * 1024);
            ImageIO.write(img, "png", bos);
            synchronized (frameLock) {
                latestPng = bos.toByteArray();
                seq++;
                frameLock.notifyAll();
            }
        } catch (IOException e) {
            // ignore
        }
    }

    // ------------------------------------------------------------------ http
    private boolean authorized(HttpExchange ex) throws IOException {
        String q = ex.getRequestURI().getRawQuery();
        if (q != null) {
            for (String kv : q.split("&")) {
                if (kv.equals("token=" + token) && !token.isEmpty()) return true;
            }
        }
        reply(ex, 403, "text/plain", "forbidden".getBytes(StandardCharsets.UTF_8));
        return false;
    }

    private static int queryInt(HttpExchange ex, String key, int dflt) {
        String q = ex.getRequestURI().getRawQuery();
        if (q == null) return dflt;
        for (String kv : q.split("&")) {
            if (kv.startsWith(key + "=")) return parseInt(kv.substring(key.length() + 1), dflt);
        }
        return dflt;
    }

    private void handleFrame(HttpExchange ex) throws IOException {
        if (!authorized(ex)) return;
        int since = queryInt(ex, "seq", 0);
        byte[] data;
        int cur;
        synchronized (frameLock) {
            long deadline = System.currentTimeMillis() + 1500;
            try {
                while (seq <= since && !stopping) {
                    long left = deadline - System.currentTimeMillis();
                    if (left <= 0) break;
                    frameLock.wait(left);
                }
            } catch (InterruptedException ignored) { }
            data = latestPng;
            cur = seq;
        }
        ex.getResponseHeaders().add("X-Seq", Integer.toString(cur));
        ex.getResponseHeaders().add("X-Width", Integer.toString(width));
        ex.getResponseHeaders().add("X-Height", Integer.toString(height));
        if (cur <= since) {
            reply(ex, 204, "text/plain", new byte[0]);
        } else {
            reply(ex, 200, "image/png", data);
        }
    }

    /**
     * Commands, one per line:
     *   move X Y | down X Y B | up X Y B | wheel X Y N | keydown CODE [KEY] | keyup CODE [KEY]
     * where B is 0/1/2 (left/middle/right) and CODE is a DOM KeyboardEvent.code (KEY is ignored).
     */
    private void handleInput(HttpExchange ex) throws IOException {
        if (!authorized(ex)) return;
        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        for (String line : body.split("\n")) {
            String[] t = line.trim().split(" ");
            if (t.length == 0 || t[0].isEmpty()) continue;
            try {
                switch (t[0]) {
                    case "move": mouse(MouseEvent.MOUSE_MOVED, i(t, 1), i(t, 2), 0); break;
                    case "down": mouse(MouseEvent.MOUSE_PRESSED, i(t, 1), i(t, 2), i(t, 3)); break;
                    case "up": mouse(MouseEvent.MOUSE_RELEASED, i(t, 1), i(t, 2), i(t, 3)); break;
                    case "wheel": wheel(i(t, 1), i(t, 2), i(t, 3)); break;
                    case "keydown": key(true, t[1]); break;
                    case "keyup": key(false, t[1]); break;
                    default: break;
                }
            } catch (RuntimeException e) {
                // malformed or unmappable input is dropped
            }
        }
        reply(ex, 204, "text/plain", new byte[0]);
    }

    private static int i(String[] t, int idx) { return Integer.parseInt(t[idx]); }

    private static void reply(HttpExchange ex, int status, String type, byte[] body) throws IOException {
        ex.getResponseHeaders().add("Content-Type", type);
        ex.getResponseHeaders().add("Cache-Control", "no-store");
        if (status == 204) {
            ex.sendResponseHeaders(204, -1);
        } else {
            ex.sendResponseHeaders(status, body.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(body); }
        }
        ex.close();
    }

    // ------------------------------------------------------------------ input
    private static int buttonMask(int b) {
        return b == 1 ? InputEvent.BUTTON2_DOWN_MASK : b == 2 ? InputEvent.BUTTON3_DOWN_MASK : InputEvent.BUTTON1_DOWN_MASK;
    }

    private static int awtButton(int b) {
        return b == 1 ? MouseEvent.BUTTON2 : b == 2 ? MouseEvent.BUTTON3 : MouseEvent.BUTTON1;
    }

    private void mouse(int id, int x, int y, int button) {
        Point p = frame.getLocationOnScreen();
        robot.mouseMove(p.x + clamp(x, 0, width - 1), p.y + clamp(y, 0, height - 1));
        if (id == MouseEvent.MOUSE_PRESSED) robot.mousePress(buttonMask(button));
        if (id == MouseEvent.MOUSE_RELEASED) robot.mouseRelease(buttonMask(button));
    }

    private void wheel(int x, int y, int amount) {
        Point p = frame.getLocationOnScreen();
        robot.mouseMove(p.x + clamp(x, 0, width - 1), p.y + clamp(y, 0, height - 1));
        robot.mouseWheel(amount);
    }

    private void key(boolean down, String code) {
        Integer vk = VK.get(code);
        if (vk == null) return;
        if (down) robot.keyPress(vk); else robot.keyRelease(vk);
    }

    private static final Map<String, Integer> VK = new HashMap<>();
    static {
        for (char c = 'A'; c <= 'Z'; c++) VK.put("Key" + c, (int) c);
        for (char c = '0'; c <= '9'; c++) {
            VK.put("Digit" + c, (int) c);
            VK.put("Numpad" + c, KeyEvent.VK_NUMPAD0 + (c - '0'));
        }
        for (int n = 1; n <= 12; n++) VK.put("F" + n, KeyEvent.VK_F1 + n - 1);
        Object[][] named = {
            {"Enter", KeyEvent.VK_ENTER}, {"NumpadEnter", KeyEvent.VK_ENTER}, {"Space", KeyEvent.VK_SPACE},
            {"Backspace", KeyEvent.VK_BACK_SPACE}, {"Tab", KeyEvent.VK_TAB}, {"Escape", KeyEvent.VK_ESCAPE},
            {"Delete", KeyEvent.VK_DELETE}, {"Insert", KeyEvent.VK_INSERT}, {"Home", KeyEvent.VK_HOME},
            {"End", KeyEvent.VK_END}, {"PageUp", KeyEvent.VK_PAGE_UP}, {"PageDown", KeyEvent.VK_PAGE_DOWN},
            {"ArrowLeft", KeyEvent.VK_LEFT}, {"ArrowRight", KeyEvent.VK_RIGHT}, {"ArrowUp", KeyEvent.VK_UP},
            {"ArrowDown", KeyEvent.VK_DOWN}, {"ShiftLeft", KeyEvent.VK_SHIFT}, {"ShiftRight", KeyEvent.VK_SHIFT},
            {"ControlLeft", KeyEvent.VK_CONTROL}, {"ControlRight", KeyEvent.VK_CONTROL},
            {"AltLeft", KeyEvent.VK_ALT}, {"AltRight", KeyEvent.VK_ALT}, {"CapsLock", KeyEvent.VK_CAPS_LOCK},
            {"Minus", KeyEvent.VK_MINUS}, {"Equal", KeyEvent.VK_EQUALS}, {"BracketLeft", KeyEvent.VK_OPEN_BRACKET},
            {"BracketRight", KeyEvent.VK_CLOSE_BRACKET}, {"Semicolon", KeyEvent.VK_SEMICOLON},
            {"Quote", KeyEvent.VK_QUOTE}, {"Backquote", KeyEvent.VK_BACK_QUOTE}, {"Backslash", KeyEvent.VK_BACK_SLASH},
            {"Comma", KeyEvent.VK_COMMA}, {"Period", KeyEvent.VK_PERIOD}, {"Slash", KeyEvent.VK_SLASH},
            {"NumpadAdd", KeyEvent.VK_ADD}, {"NumpadSubtract", KeyEvent.VK_SUBTRACT},
            {"NumpadMultiply", KeyEvent.VK_MULTIPLY}, {"NumpadDivide", KeyEvent.VK_DIVIDE},
            {"NumpadDecimal", KeyEvent.VK_DECIMAL},
        };
        for (Object[] e : named) VK.put((String) e[0], (Integer) e[1]);
    }

    // ------------------------------------------------------------------ misc
    /** Emits an event line for the browser. Extra args are alternating key, value pairs. */
    private static void event(String type, String message, String... extra) {
        StringBuilder sb = new StringBuilder("{\"type\":").append(quote(type));
        if (type.equals("showDocument")) sb.append(",\"url\":").append(quote(message));
        else sb.append(",\"message\":").append(quote(message));
        for (int k = 0; k + 1 < extra.length; k += 2) sb.append(',').append(quote(extra[k])).append(':').append(quote(extra[k + 1]));
        sb.append('}');
        synchronized (System.out) {
            System.out.println("EVT " + sb);
            System.out.flush();
        }
    }

    private static String quote(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (int k = 0; k < s.length(); k++) {
            char c = s.charAt(k);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c)); else sb.append(c);
            }
        }
        return sb.append('"').toString();
    }

    private void dbg(String msg) {
        if (debug) { synchronized (System.out) { System.out.println("DBG " + msg); System.out.flush(); } }
    }

    private static int parseInt(String s, int dflt) {
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return dflt; }
    }

    private static int clamp(int v, int lo, int hi) { return Math.max(lo, Math.min(hi, v)); }
}
