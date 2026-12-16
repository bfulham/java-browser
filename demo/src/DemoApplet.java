import java.applet.Applet;
import java.awt.*;
import java.awt.event.*;

/** A deliberately period-correct applet: AWT widgets, a paint thread, parameters, showStatus. */
public class DemoApplet extends Applet implements Runnable, ActionListener {
    /** Shared by every DemoApplet in the same class loader, like a login kept in a static field. */
    static int instances = 0;
    private Thread anim;
    private int frame = 0;
    private int clicks = 0;
    private String message = "Hello from Java";
    private Button button;
    private TextField field;
    private Label echo;

    public void init() {
        System.out.println("INIT " + (++instances));
        String m = getParameter("message");
        if (m != null) message = m;
        setBackground(new Color(0xE8F0FF));
        setLayout(null);
        button = new Button("Click me");
        button.setBounds(10, 100, 90, 28);
        button.addActionListener(this);
        add(button);
        field = new TextField("type here", 14);
        field.setBounds(110, 100, 150, 28);
        add(field);
        echo = new Label("clicks: 0");
        echo.setBounds(10, 132, 250, 20);
        add(echo);
        showStatus("DemoApplet initialised");
    }

    public void start() {
        anim = new Thread(this);
        anim.setDaemon(true);
        anim.start();
    }

    public void stop() { anim = null; }

    public void destroy() { System.out.println("DESTROY"); }

    public void run() {
        while (Thread.currentThread() == anim) {
            frame++;
            repaint();
            try { Thread.sleep(40); } catch (InterruptedException e) { return; }
        }
    }

    public void actionPerformed(ActionEvent e) {
        clicks++;
        echo.setText("clicks: " + clicks + "  text: " + field.getText());
        System.out.println("CLICK " + clicks + " text=" + field.getText());
        showStatus("Button pressed " + clicks + " times");
    }

    public void update(Graphics g) { paint(g); }

    public void paint(Graphics g) {
        Dimension d = getSize();
        g.setColor(getBackground());
        g.fillRect(0, 0, d.width, 96);
        int x = (frame * 4) % (d.width - 40);
        g.setColor(Color.RED);
        g.fillOval(x, 50, 36, 36);
        g.setColor(Color.BLUE);
        g.setFont(new Font("SansSerif", Font.BOLD, 18));
        g.drawString(message, 10, 28);
        g.setColor(Color.BLACK);
        g.setFont(new Font("Monospaced", Font.PLAIN, 11));
        g.drawString("java " + System.getProperty("java.version") + " / frame " + frame, 10, 44);
        super.paint(g);
    }
}
