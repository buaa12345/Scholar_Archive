package ci;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/** Let JaCoCo and Spring run their shutdown hooks even on Windows where kill is abrupt. */
public final class CoveredMain {
    public static void main(String[] args) throws Exception {
        Path stop = Path.of(System.getenv("CI_STOP_FILE"));
        Thread watcher = new Thread(() -> {
            try {
                while (!Files.exists(stop)) Thread.sleep(200);
                System.exit(0);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }, "integration-shutdown");
        watcher.setDaemon(true);
        watcher.start();
        Class.forName(args[0]).getMethod("main", String[].class)
            .invoke(null, (Object) Arrays.copyOfRange(args, 1, args.length));
    }
}
