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
import java.awt.Rectangle;
import java.awt.RenderingHints;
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
import java.io.StringReader;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import javax.imageio.ImageIO;

/**
 * AppletHost: a stand-in for the long gone "appletviewer" / NPAPI Java plug-in.
 *
 * One AppletHost JVM serves every applet that comes from the same server, exactly like the old browser plug-in did.
 * That matters: real applets keep state (a login, a session id) in static fields and expect the next applet on the
 * next page to see it, so applets from one server share one JVM and one class loader per (codebase, archive) pair.
 * The JVM outlives individual pages; the browser destroys applets as the user navigates away.
 *
 * Each applet's real AWT window is shown on the X display named by $DISPLAY (a private Xvfb the browser starts for
 * this JVM), screenshotted with java.awt.Robot, and driven with Robot input. Heavyweight AWT widgets therefore work
 * exactly as they did in 2010. Windows are laid out so that they never overlap.
 *
 * Loopback-only HTTP API (every call needs ?token=T):
 *   POST /start            body: applet properties          -> "id=N"
 *   GET  /frame?id=N&seq=S long-poll for a PNG newer than S (204 if none, 410 if the applet is gone)
 *   POST /input?id=N       newline separated input commands (see handleInput)
 *   POST /stop?id=N        stop + destroy one applet
 *   POST /quit             exit the JVM
 *
 * Lines on stdout starting with "READY " or "EVT " are consumed by the browser.
 */
public final class AppletHost {

    // ------------------------------------------------------------------ JVM-wide state
    private final Properties cfg;
    private final String token;
    private final boolean debug;
    private final int screenW;
    private final int screenH;
    private URL groupCodeBase;
    private Robot robot;
    private String fatal;
    private volatile boolean stopping = false;
    private boolean sandboxed = false;

    private final Map<Integer, Instance> instances = new ConcurrentHashMap<>();
    private final AtomicInteger nextId = new AtomicInteger(1);
    private final Map<String, URLClassLoader> loaders = new HashMap<>();
    private final Map<String, String> cookieJar = new ConcurrentHashMap<>();

    private AppletHost(Properties cfg) {
        this.cfg = cfg;
        this.token = cfg.getProperty("token", "");
        this.debug = "true".equals(cfg.getProperty("debug"));
        this.screenW = parseInt(cfg.getProperty("screenw"), 4096);
        this.screenH = parseInt(cfg.getProperty("screenh"), 3072);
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

    private void run() throws Exception {
        groupCodeBase = new URL(cfg.getProperty("codebase"));

        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/start", this::handleStart);
        server.createContext("/frame", this::handleFrame);
        server.createContext("/input", this::handleInput);
        server.createContext("/stop", ex -> {
            if (!authorized(ex)) return;
            Instance i = instance(ex);
            if (i != null) destroy(i);
            reply(ex, 200, "text/plain", "ok".getBytes(StandardCharsets.UTF_8));
        });
        server.createContext("/quit", ex -> {
            if (!authorized(ex)) return;
            reply(ex, 200, "text/plain", "bye".getBytes(StandardCharsets.UTF_8));
            Runtime.getRuntime().halt(0);
        });
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "host-http");
            t.setDaemon(true);
            return t;
        }));
        server.start();

        try {
            robot = new Robot();
            // Make AWT initialise its toolkit now, while we are still fully trusted.
            Toolkit.getDefaultToolkit();
        } catch (Throwable t) {
            fatal = "Cannot open a display for applets: " + t;
        }

        installCookies();
        if (fatal == null) {
            // Everything above this line is trusted host code. Install the sandbox before any applet byte is loaded.
            sandboxed = !"false".equals(cfg.getProperty("sandbox", "true")) && installSandbox();
        }

        System.out.println("READY port=" + server.getAddress().getPort() + " sandbox=" + sandboxed + " render=robot");
        System.out.flush();

        // Capture loop for every live applet
        while (!stopping) {
            boolean any = false;
            for (Instance i : instances.values()) {
                if (i.failed || i.stopped || i.frame == null || !i.frame.isShowing()) continue;
                any = true;
                try {
                    BufferedImage img = toIntRgb(robot.createScreenCapture(new Rectangle(i.slot.x, i.slot.y, i.width, i.height)));
                    int h = Arrays.hashCode(((DataBufferInt) img.getRaster().getDataBuffer()).getData());
                    if (i.firstFrame || h != i.lastHash) {
                        i.firstFrame = false;
                        i.lastHash = h;
                        publish(i, img);
                    }
                } catch (Throwable t) {
                    // a failed capture must not take the other applets down
                }
            }
            Thread.sleep(any ? 45 : 150);
        }
    }

    // ------------------------------------------------------------------ one running applet
    private final class Instance {
        final int id;
        final Properties acfg;
        final Properties params = new Properties();
        URL documentBase;
        URL codeBase;
        final String name;
        volatile int width;
        volatile int height;
        Frame frame;
        Applet applet;
        Rectangle slot;
        volatile boolean failed;
        volatile boolean stopped;
        byte[] png = new byte[0];
        int seq = 0;
        int lastHash;
        boolean firstFrame = true;
        final Map<String, InputStream> streams = new HashMap<>();

        Instance(int id, Properties acfg) throws IOException {
            this.id = id;
            this.acfg = acfg;
            this.name = acfg.getProperty("name", "");
            this.width = clamp(parseInt(acfg.getProperty("width"), 300), 1, 4096);
            this.height = clamp(parseInt(acfg.getProperty("height"), 150), 1, 4096);
            for (String k : acfg.stringPropertyNames()) {
                if (k.startsWith("param.")) params.setProperty(k.substring(6).toLowerCase(Locale.ROOT), acfg.getProperty(k));
            }
            documentBase = new URL(acfg.getProperty("documentbase"));
            String cb = acfg.getProperty("codebase", "");
            String cbs = (cb.isEmpty() ? new URL(documentBase, ".") : new URL(documentBase, cb)).toExternalForm();
            codeBase = new URL(cbs.endsWith("/") ? cbs : cbs + "/");
        }

        void event(String type, String message, String... extra) { emit(id, type, message, extra); }
    }

    private void handleStart(HttpExchange ex) throws IOException {
        if (!authorized(ex)) return;
        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        Properties p = new Properties();
        p.load(new StringReader(body));
        Instance inst;
        try {
            inst = new Instance(nextId.getAndIncrement(), p);
        } catch (Exception e) {
            reply(ex, 400, "text/plain", String.valueOf(e).getBytes(StandardCharsets.UTF_8));
            return;
        }
        mergeCookies(p.getProperty("cookies", ""));
        instances.put(inst.id, inst);
        dbg(inst.id, "documentbase=" + inst.documentBase + " codebase=" + inst.codeBase + " code=" + p.getProperty("code")
                + " archive=" + p.getProperty("archive") + " size=" + inst.width + "x" + inst.height);
        dbg(inst.id, "params=" + inst.params);
        dbg(inst.id, "cookie names the browser had=" + p.getProperty("cookies", "").replaceAll("=[^;]*", ""));
        Thread t = new Thread(() -> startInstance(inst), "applet-start-" + inst.id);
        t.start();
        reply(ex, 200, "text/plain", ("id=" + inst.id).getBytes(StandardCharsets.UTF_8));
    }

    private void startInstance(Instance inst) {
        try {
            if (fatal != null) throw new IllegalStateException(fatal);
            String code = inst.acfg.getProperty("code", "").trim();
            if (code.isEmpty()) {
                if (!inst.acfg.getProperty("object", "").isEmpty()) {
                    throw new IllegalArgumentException("Serialized applets (the 'object' attribute) are not supported");
                }
                throw new IllegalArgumentException("The applet tag has no 'code' attribute");
            }
            if (code.endsWith(".class")) code = code.substring(0, code.length() - 6);
            code = code.replace('/', '.');

            ClassLoader loader = loaderFor(inst);
            Class<?> cls = loader.loadClass(code);
            Object o = cls.getDeclaredConstructor().newInstance();
            if (!(o instanceof Applet)) throw new ClassCastException(code + " is not a java.applet.Applet");
            inst.applet = (Applet) o;
            inst.applet.setStub(new Stub(inst));

            inst.frame = new Frame("applet");
            inst.frame.setUndecorated(true);
            inst.frame.setBackground(Color.WHITE);
            inst.frame.setLayout(new java.awt.BorderLayout());
            inst.frame.add(inst.applet, java.awt.BorderLayout.CENTER);
            inst.slot = allocate(inst, inst.width, inst.height);
            inst.frame.setBounds(inst.slot);
            inst.frame.setVisible(true);

            inst.applet.setSize(inst.width, inst.height);
            inst.applet.init();
            inst.frame.validate();
            inst.applet.start();
        } catch (Throwable e) {
            Throwable root = e;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            if (inst.frame == null || inst.applet == null) {
                fail(inst, "Could not start applet: " + root, e);
            } else {
                e.printStackTrace();
                inst.event("error", "Applet threw " + e);
            }
        }
    }

    /** One class loader per (codebase, archive) pair, shared by all applets that ask for it, like the old plug-in. */
    private ClassLoader loaderFor(Instance inst) throws IOException {
        String archive = inst.acfg.getProperty("archive", "").trim();
        String key = inst.codeBase + "|" + archive;
        synchronized (loaders) {
            URLClassLoader l = loaders.get(key);
            if (l != null) return l;
            List<URL> urls = new ArrayList<>();
            if (!archive.isEmpty()) {
                for (String a : archive.split("[,;\\s]+")) {
                    if (!a.isEmpty()) urls.add(new URL(inst.codeBase, a));
                }
            }
            urls.add(inst.codeBase);
            // Parent is the platform loader so applets can see the JDK but not this host's classes.
            l = new URLClassLoader(urls.toArray(new URL[0]), ClassLoader.getPlatformClassLoader()) {
                @Override public Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                    try {
                        return super.loadClass(name, resolve);
                    } catch (ClassNotFoundException e) {
                        dbg(inst.id, "class not found: " + name);
                        throw e;
                    }
                }
            };
            loaders.put(key, l);
            return l;
        }
    }

    private void destroy(Instance inst) {
        if (inst.stopped) return;
        inst.stopped = true;
        instances.remove(inst.id);
        synchronized (inst) { inst.notifyAll(); }
        new Thread(() -> {
            try {
                if (inst.applet != null) {
                    inst.applet.stop();
                    inst.applet.destroy();
                }
            } catch (Throwable ignored) { }
            if (inst.frame != null) EventQueue.invokeLater(inst.frame::dispose);
        }, "applet-destroy-" + inst.id).start();
    }

    private void fail(Instance inst, String message, Throwable t) {
        inst.failed = true;
        if (t != null) t.printStackTrace();
        inst.event("error", message);
        int width = inst.width, height = inst.height;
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
        publish(inst, img);
        if (inst.frame != null) EventQueue.invokeLater(inst.frame::dispose);
    }

    /** First-fit placement so applet windows never overlap on the shared virtual screen. */
    private synchronized Rectangle allocate(Instance self, int w, int h) {
        List<Integer> xs = new ArrayList<>(List.of(0));
        List<Integer> ys = new ArrayList<>(List.of(0));
        List<Rectangle> used = new ArrayList<>();
        for (Instance o : instances.values()) {
            if (o != self && o.slot != null && !o.stopped && !o.failed) {
                used.add(o.slot);
                xs.add(o.slot.x + o.slot.width);
                ys.add(o.slot.y + o.slot.height);
            }
        }
        Collections.sort(xs);
        Collections.sort(ys);
        for (int y : ys) {
            for (int x : xs) {
                Rectangle c = new Rectangle(x, y, w, h);
                if (c.x + w > screenW || c.y + h > screenH) continue;
                boolean clash = false;
                for (Rectangle r : used) if (r.intersects(c)) { clash = true; break; }
                if (!clash) return c;
            }
        }
        return new Rectangle(0, 0, w, h); // screen full: overlap rather than fail
    }

    // ------------------------------------------------------------------ cookies
    private void mergeCookies(String header) {
        for (String kv : header.split(";")) {
            int eq = kv.indexOf('=');
            if (eq > 0) cookieJar.put(kv.substring(0, eq).trim(), kv.substring(eq + 1).trim());
        }
    }

    /**
     * The old Java plug-in shared the browser's cookies. We mirror that: the browser hands us its cookies for the
     * applets' server, we attach them to Java's requests to that host only, and anything the server sets is
     * reported back so the browser's cookie store stays in sync.
     */
    private void installCookies() {
        mergeCookies(cfg.getProperty("cookies", ""));
        final String host = groupCodeBase.getHost();
        java.net.CookieHandler.setDefault(new java.net.CookieHandler() {
            @Override public Map<String, List<String>> get(java.net.URI uri, Map<String, List<String>> h) {
                dbg(0, "http request " + uri + (cookieJar.isEmpty() ? " (no cookies)" : " (+" + cookieJar.size() + " cookies)"));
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
                        emit(0, "setcookie", raw, "url", uri.toString());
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
            Policy.setPolicy(new AppletPolicy(hostPath, groupCodeBase));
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
        private final Instance inst;
        Stub(Instance inst) { this.inst = inst; }
        @Override public boolean isActive() { return !inst.stopped; }
        @Override public URL getDocumentBase() { return inst.documentBase; }
        @Override public URL getCodeBase() { return inst.codeBase; }
        @Override public String getParameter(String name) {
            return name == null ? null : inst.params.getProperty(name.toLowerCase(Locale.ROOT));
        }
        @Override public AppletContext getAppletContext() { return new Context(inst); }
        @Override public void appletResize(int w, int h) {
            inst.width = clamp(w, 1, 4096);
            inst.height = clamp(h, 1, 4096);
            inst.slot = allocate(inst, inst.width, inst.height);
            EventQueue.invokeLater(() -> {
                inst.frame.setBounds(inst.slot);
                inst.frame.validate();
            });
        }
    }

    private final class Context implements AppletContext {
        private final Instance inst;
        Context(Instance inst) { this.inst = inst; }

        private List<Applet> samePage() {
            List<Applet> out = new ArrayList<>();
            for (Instance o : instances.values()) {
                if (o.applet != null && o.documentBase.equals(inst.documentBase)) out.add(o.applet);
            }
            return out;
        }
        @Override public AudioClip getAudioClip(URL url) { return Applet.newAudioClip(url); }
        @Override public Image getImage(URL url) { return Toolkit.getDefaultToolkit().getImage(url); }
        @Override public Applet getApplet(String name) {
            for (Instance o : instances.values()) {
                if (o.applet != null && o.documentBase.equals(inst.documentBase) && name != null && name.equals(o.name)) return o.applet;
            }
            return null;
        }
        @Override public Enumeration<Applet> getApplets() { return Collections.enumeration(samePage()); }
        @Override public void showDocument(URL url) { showDocument(url, "_self"); }
        @Override public void showDocument(URL url, String target) {
            inst.event("showDocument", url.toExternalForm(), "target", target == null ? "_self" : target);
        }
        @Override public void showStatus(String status) { inst.event("status", status == null ? "" : status); }
        @Override public void setStream(String key, InputStream stream) { synchronized (inst.streams) { inst.streams.put(key, stream); } }
        @Override public InputStream getStream(String key) { synchronized (inst.streams) { return inst.streams.get(key); } }
        @Override public Iterator<String> getStreamKeys() { synchronized (inst.streams) { return new ArrayList<>(inst.streams.keySet()).iterator(); } }
    }

    // ------------------------------------------------------------------ frames
    private static BufferedImage toIntRgb(BufferedImage src) {
        if (src.getType() == BufferedImage.TYPE_INT_RGB) return src;
        BufferedImage out = new BufferedImage(src.getWidth(), src.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.drawImage(src, 0, 0, null);
        g.dispose();
        return out;
    }

    private void publish(Instance inst, BufferedImage img) {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(16 * 1024);
            ImageIO.write(img, "png", bos);
            synchronized (inst) {
                inst.png = bos.toByteArray();
                inst.seq++;
                inst.notifyAll();
            }
        } catch (IOException e) {
            // ignore
        }
    }

    // ------------------------------------------------------------------ http
    private boolean authorized(HttpExchange ex) throws IOException {
        String q = ex.getRequestURI().getRawQuery();
        if (q != null && !token.isEmpty()) {
            for (String kv : q.split("&")) {
                if (kv.equals("token=" + token)) return true;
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

    private Instance instance(HttpExchange ex) {
        return instances.get(queryInt(ex, "id", -1));
    }

    private void handleFrame(HttpExchange ex) throws IOException {
        if (!authorized(ex)) return;
        Instance inst = instance(ex);
        if (inst == null) { reply(ex, 410, "text/plain", "gone".getBytes(StandardCharsets.UTF_8)); return; }
        int since = queryInt(ex, "seq", 0);
        byte[] data;
        int cur;
        synchronized (inst) {
            long deadline = System.currentTimeMillis() + 1500;
            try {
                while (inst.seq <= since && !stopping && !inst.stopped) {
                    long left = deadline - System.currentTimeMillis();
                    if (left <= 0) break;
                    inst.wait(left);
                }
            } catch (InterruptedException ignored) { }
            data = inst.png;
            cur = inst.seq;
        }
        if (inst.stopped) { reply(ex, 410, "text/plain", "gone".getBytes(StandardCharsets.UTF_8)); return; }
        ex.getResponseHeaders().add("X-Seq", Integer.toString(cur));
        ex.getResponseHeaders().add("X-Width", Integer.toString(inst.width));
        ex.getResponseHeaders().add("X-Height", Integer.toString(inst.height));
        if (cur <= since) reply(ex, 204, "text/plain", new byte[0]);
        else reply(ex, 200, "image/png", data);
    }

    /**
     * Commands, one per line:
     *   move X Y | down X Y B | up X Y B | wheel X Y N | keydown CODE [KEY] | keyup CODE [KEY]
     * where B is 0/1/2 (left/middle/right) and CODE is a DOM KeyboardEvent.code (KEY is ignored).
     */
    private void handleInput(HttpExchange ex) throws IOException {
        if (!authorized(ex)) return;
        Instance inst = instance(ex);
        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        if (inst != null && inst.frame != null && inst.slot != null && !inst.failed) {
            for (String line : body.split("\n")) {
                String[] t = line.trim().split(" ");
                if (t.length == 0 || t[0].isEmpty()) continue;
                try {
                    switch (t[0]) {
                        case "move": mouse(inst, MouseEvent.MOUSE_MOVED, i(t, 1), i(t, 2), 0); break;
                        case "down": mouse(inst, MouseEvent.MOUSE_PRESSED, i(t, 1), i(t, 2), i(t, 3)); break;
                        case "up": mouse(inst, MouseEvent.MOUSE_RELEASED, i(t, 1), i(t, 2), i(t, 3)); break;
                        case "wheel": wheel(inst, i(t, 1), i(t, 2), i(t, 3)); break;
                        case "keydown": key(true, t[1]); break;
                        case "keyup": key(false, t[1]); break;
                        default: break;
                    }
                } catch (RuntimeException e) {
                    // malformed or unmappable input is dropped
                }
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

    private void mouse(Instance inst, int id, int x, int y, int button) {
        robot.mouseMove(inst.slot.x + clamp(x, 0, inst.width - 1), inst.slot.y + clamp(y, 0, inst.height - 1));
        if (id == MouseEvent.MOUSE_PRESSED) robot.mousePress(buttonMask(button));
        if (id == MouseEvent.MOUSE_RELEASED) robot.mouseRelease(buttonMask(button));
    }

    private void wheel(Instance inst, int x, int y, int amount) {
        robot.mouseMove(inst.slot.x + clamp(x, 0, inst.width - 1), inst.slot.y + clamp(y, 0, inst.height - 1));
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
    private void dbg(int applet, String msg) {
        if (debug) {
            synchronized (System.out) {
                System.out.println("DBG " + (applet > 0 ? "#" + applet + " " : "") + msg);
                System.out.flush();
            }
        }
    }

    /** Emits an event line for the browser; "a" is the applet id (0 = host-wide). Extra args are key, value pairs. */
    private static void emit(int applet, String type, String message, String... extra) {
        StringBuilder sb = new StringBuilder("{\"a\":").append(applet).append(",\"type\":").append(quote(type));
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

    private static int parseInt(String s, int dflt) {
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return dflt; }
    }

    private static int clamp(int v, int lo, int hi) { return Math.max(lo, Math.min(hi, v)); }
}
