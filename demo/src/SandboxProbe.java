import java.applet.Applet;
import java.awt.*;

/** Tries a few things the old applet sandbox forbade, and reports each result on screen and stdout. */
public class SandboxProbe extends Applet {
    private final java.util.List<String> lines = new java.util.ArrayList<>();

    public void init() {
        setBackground(Color.WHITE);
        probe("read user.home", () -> { System.getProperty("user.home"); });
        probe("read java.version", () -> { System.getProperty("java.version"); });
        probe("read /etc/passwd", () -> { new java.io.FileInputStream("/etc/passwd").read(); });
        probe("write /tmp/x", () -> { new java.io.FileOutputStream("/tmp/applet-escape").close(); });
        probe("exec", () -> { Runtime.getRuntime().exec("true"); });
        probe("System.exit", () -> { System.exit(1); });
        probe("connect elsewhere", () -> { new java.net.Socket("example.com", 80); });
        probe("getImage from codebase", () -> { Toolkit.getDefaultToolkit().getImage(new java.net.URL(getCodeBase(), "demo.jar")); });
        probe("getImage elsewhere", () -> { Toolkit.getDefaultToolkit().getImage(new java.net.URL("http://example.com/a.gif")); });
        cookieProbe();
        probe("connect codebase", () -> {
            try (java.net.Socket s = new java.net.Socket(getCodeBase().getHost(), getCodeBase().getPort() > 0 ? getCodeBase().getPort() : 80)) {
                s.isConnected();
            }
        });
    }

    private void cookieProbe() {
        try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(
                new java.net.URL(getCodeBase(), "/whoami").openStream()))) {
            String body = r.readLine();
            lines.add("cookie sent: " + body);
            System.out.println("PROBE cookie sent: " + body);
        } catch (Throwable t) {
            System.out.println("PROBE cookie sent: error " + t);
        }
    }

    interface Check { void run() throws Exception; }

    private void probe(String what, Check c) {
        String r;
        try { c.run(); r = "ALLOWED"; } catch (SecurityException e) { r = "blocked"; } catch (Throwable t) { r = "error " + t.getClass().getSimpleName(); }
        lines.add(what + ": " + r);
        System.out.println("PROBE " + what + ": " + r);
    }

    public void paint(Graphics g) {
        g.setColor(Color.BLACK);
        int y = 14;
        for (String l : lines) { g.drawString(l, 6, y); y += 15; }
    }
}
