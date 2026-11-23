import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.prefs.AbstractPreferences;
import java.util.prefs.Preferences;
import java.util.prefs.PreferencesFactory;

/** Development-only launcher. Its lease also stops the JVM if the Python runner disappears. */
public final class DesktopSmoke {
    public static void main(String[] args) throws Exception {
        Path session = Path.of(args[0]);
        long seconds = Long.parseLong(args[1]);
        if (seconds < 1 || seconds > 1800) throw new IllegalArgumentException("Invalid smoke lifetime");
        if (Files.exists(session.resolve("stop.request"))) {
            Files.writeString(session.resolve("exit.reason"), "stop requested");
            return;
        }
        System.setProperty("user.home", session.resolve("home").toString());
        System.setProperty("java.util.prefs.PreferencesFactory", MemoryPreferences.class.getName());
        Thread expiry = new Thread(() -> {
            long deadline = System.nanoTime() + seconds * 1_000_000_000L;
            try {
                while (System.nanoTime() < deadline && !Files.exists(session.resolve("stop.request"))) {
                    Thread.sleep(200);
                }
                boolean requested = Files.exists(session.resolve("stop.request"));
                Files.writeString(session.resolve("exit.reason"), requested ? "stop requested" : "lifetime expired");
                System.exit(requested ? 0 : 124);
            } catch (Exception error) {
                error.printStackTrace();
                System.exit(1);
            }
        }, "desktop-smoke-expiry");
        expiry.setDaemon(true);
        expiry.start();
        Class.forName("app.tvlink.desktop.MainKt").getMethod("main").invoke(null);
    }

    public static final class MemoryPreferences implements PreferencesFactory {
        private final Preferences root = new Node(null, "");

        public MemoryPreferences() {
            root.node("app/tvlink/device-history").put("last.ip", "127.0.0.1");
        }

        public Preferences userRoot() { return root; }
        public Preferences systemRoot() { return root; }
    }

    private static final class Node extends AbstractPreferences {
        private final Map<String, String> values = new HashMap<>();
        private final Map<String, Node> nodes = new HashMap<>();

        Node(AbstractPreferences parent, String name) { super(parent, name); }
        protected void putSpi(String key, String value) { values.put(key, value); }
        protected String getSpi(String key) { return values.get(key); }
        protected void removeSpi(String key) { values.remove(key); }
        protected void removeNodeSpi() { values.clear(); nodes.clear(); }
        protected String[] keysSpi() { return values.keySet().toArray(new String[0]); }
        protected String[] childrenNamesSpi() { return nodes.keySet().toArray(new String[0]); }
        protected AbstractPreferences childSpi(String name) { return nodes.computeIfAbsent(name, key -> new Node(this, key)); }
        protected void syncSpi() { }
        protected void flushSpi() { }
    }
}
