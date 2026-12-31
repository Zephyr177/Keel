import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileWriter;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.lang.instrument.Instrumentation;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;

/** Attach agent that runs PaperSmokeClient inside a live Paper or Folia server process. */
public class PaperSmokeAgent {
    public static void agentmain(String args, Instrumentation inst) throws Exception {
        String[] parts = args.split("\\|");
        String outFile = parts[0];
        String testDir = parts[1];
        String[] clientArgs = new String[parts.length - 2];
        System.arraycopy(parts, 2, clientArgs, 0, clientArgs.length);

        ClassLoader parent = PaperSmokeAgent.class.getClassLoader();
        for (Class<?> c : inst.getAllLoadedClasses()) {
            if ("dev.keel.paper.KeelPaperPlugin".equals(c.getName()) && c.getClassLoader() != null) {
                parent = c.getClassLoader();
                break;
            }
        }
        final ClassLoader pluginLoader = parent;
        Thread thread = new Thread(() -> {
            try (PrintWriter out = new PrintWriter(new FileWriter(outFile, false))) {
                URL[] urls = {new File(testDir).toURI().toURL()};
                URLClassLoader loader = new URLClassLoader(urls, pluginLoader);
                Class<?> cls = Class.forName("dev.keel.paper.PaperSmokeClient", true, loader);
                ByteArrayOutputStream captured = new ByteArrayOutputStream();
                PrintStream stream = new PrintStream(captured, true, StandardCharsets.UTF_8);
                PrintStream previous = System.out;
                try {
                    System.setOut(stream);
                    cls.getMethod("main", String[].class).invoke(null, (Object) clientArgs);
                    System.setOut(previous);
                    out.println(captured.toString(StandardCharsets.UTF_8));
                    out.println("RESULT: PASS");
                } catch (Throwable error) {
                    System.setOut(previous);
                    out.println(captured.toString(StandardCharsets.UTF_8));
                    out.println("RESULT: FAIL " + error);
                    error.printStackTrace(out);
                }
            } catch (Throwable outer) {
                try (PrintWriter out = new PrintWriter(new FileWriter(outFile, true))) {
                    outer.printStackTrace(out);
                } catch (Exception ignored) {
                    // Nothing more we can do on a detached thread.
                }
            }
        }, "keel-smoke-agent");
        thread.setDaemon(true);
        thread.start();
    }
}
