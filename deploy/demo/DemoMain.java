package asap;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import com.zaxxer.hikari.HikariDataSource;
import asap.spring.ObsObjects;
import static asap.Json.*;
import static asap.Wire.*;

/** Public snapshot and the isolated course workflow share a frontend, never a writable store. */
public final class DemoMain {
    private static final String DATABASE = "jdbc:mysql://127.0.0.1:3306/scholar_demo_v1?";
    private static final Set<String> DEMO_STATS = Set.of("getStatsOverview", "getStatsDashboard", "getFieldStats", "getInstitutionStats", "getHotTopics");
    private final Archive archive;
    private final Api online;
    private final Api search;
    private final Api harvest;
    private final Settings settings;
    private final HikariDataSource database;
    private final DemoMail mail = new DemoMail();

    private record Code(String digits, long expires) {}
    private static final class DemoMail implements Evidence.Mail {
        private final Map<String, Code> codes = new HashMap<>();
        @Override public synchronized void send(String id, String address, String code) {
            if (!address.endsWith("@example.test")) {
                throw ApiError.field("email", "Use a fictional address ending in @example.test.");
            }
            long now = Auth.epoch();
            codes.values().removeIf(entry -> entry.expires() <= now);
            if (codes.size() >= 512) throw ApiError.retry(42901, "Demo inbox is full. Try again shortly.", 60);
            codes.put(id, new Code(code, now + 600));
        }
        synchronized Code get(String id) {
            Code entry = codes.get(id);
            if (entry == null || entry.expires() <= Auth.epoch()) throw ApiError.missing();
            return entry;
        }
    }

    DemoMain(Path index, String expected) throws IOException {
        settings = Settings.env(Settings.Role.ONLINE);
        if (!settings.jdbc().startsWith(DATABASE) || !settings.dbUser().equals("scholar_demo_v1")
            || settings.seed() || settings.migrate() || settings.liveSources() || settings.cloud() || !settings.blobMode().equals("file")
            || !settings.bind().equals("127.0.0.1") || !settings.data().isAbsolute()) {
            throw new IllegalStateException("Invalid isolated deployment settings");
        }
        archive = Archive.open(index, expected);
        // One pool across all three roles. Public archive requests never borrow a connection.
        database = new HikariDataSource();
        database.setJdbcUrl(settings.jdbc());
        database.setUsername(settings.dbUser());
        database.setPassword(settings.dbPassword());
        database.setMinimumIdle(1);
        database.setMaximumPoolSize(Integer.parseInt(Settings.get("ASAP_DB_POOL_SIZE","6")));
        database.setConnectionTimeout(5000);
        database.setValidationTimeout(2000);
        database.addDataSourceProperty("cachePrepStmts","true");
        database.addDataSourceProperty("useLocalSessionState","true");
        online = new Api(settings, ObsObjects.open(settings,Settings.get("ASAP_MATERIALS_OBS","off")), Auth.PORTABLE, mail, database);
        search = api(Settings.Role.SEARCH);
        harvest = api(Settings.Role.CRAWL_CONTROL);
        installDemoCatalog();
    }

    private Api api(Settings.Role role) {
        Settings mode = Settings.env(role);
        return new Api(mode, ObjectsStore.local(mode), Auth.PORTABLE, mail, database);
    }

    private void installDemoCatalog() throws IOException {
        D fixture = read(Files.readAllBytes(settings.contract().resolveSibling("fixtures.json")));
        online.store.tx(() -> {
            if (online.store.find("meta", "demo-fixtures-v1") != null) return null;
            var keys = Map.of("institutions", "institutionId", "fields", "fieldId", "scholars", "scholarId",
                "portals", "portalId", "achievements", "achievementId", "sources", "sourceId");
            for (var key : keys.entrySet()) {
                for (D original : fixture.rows(key.getKey())) {
                    D row = switch (key.getKey()) {
                        case "scholars" -> original.with("verificationEmails", original.ids("verificationEmails")
                            .stream().map(email -> email.substring(0, email.lastIndexOf('@')) + "@example.test").toList());
                        case "achievements" -> original.with("isSimulated", true);
                        default -> original;
                    };
                    online.store.save(key.getKey(), row.s(key.getValue()), row);
                    if (key.getKey().equals("achievements") && Records.visible(row)) {
                        online.store.save("searchIndex", row.s("achievementId"),
                            Records.summary(row).with("abstractText", row.s("abstractText")));
                    }
                }
            }
            online.store.save("meta", "demo-fixtures-v1", d("at", time()));
            return null;
        });
    }

    private Response demoCode(Request request, String verificationId) {
        if (!request.method().equals("GET") || !verificationId.matches("V[0-9a-f-]{36}")) throw ApiError.missing();
        var actor = online.auth.identify(request.h("Authorization"));
        D challenge = online.store.require("emailChallenge", verificationId);
        if (!challenge.s("accountId").equals(actor.id()) || challenge.b("used") ||
            challenge.n("expires") <= Auth.epoch() || !challenge.s("email").endsWith("@example.test")) throw ApiError.missing();
        return Response.json(200, d("code", 0, "data", d("code", mail.get(verificationId).digits())))
            .add(Map.of("Cache-Control", "no-store", "X-Content-Type-Options", "nosniff"));
    }

    Response handle(Request original) {
        // The local HTTPS proxy overwrites X-Real-IP. Direct traffic cannot reach this listener.
        String forwarded = original.h("X-Real-IP");
        String remote = forwarded.matches("[0-9a-fA-F:.]{3,64}") ? forwarded : original.remote();
        Request req = new Request(original.method(), original.path(), original.query(),
            original.headers(), original.bytes(), remote);
        String path = req.path();
        try {
            if (path.equals("/readyz")) return Response.json(200, d("status", "UP", "mode", "FULL_DEMO",
                "database", online.store.require("meta", "demo-fixtures-v1") != null ? "ready" : "unavailable"));
            if (path.startsWith("/api/v1/demo/inbox/")) return demoCode(req, path.substring("/api/v1/demo/inbox/".length()));
            if (path.startsWith("/demo/") || path.equals("/openapi.json")) return online.handle(req);
            if (path.equals("/auth/orcid/callback")) return archive.handle(
                new Request(req.method(), "/index.html", req.query(), req.headers(), req.bytes(), req.remote()));
            if (!path.startsWith("/api/v1/") || path.startsWith("/api/v1/discovery/")) return archive.handle(req);

            var match = online.contract.match(req.method(), path);
            String operation = match.route().op();
            var params = parameters(req.query());
            boolean simulated = params.getOrDefault("dataScope", List.of()).equals(List.of("SIMULATED"));
            boolean demoReference = req.h("X-Demo-Catalog").equals("1");
            if (match.route().owner() == Settings.Role.SEARCH) {
                if (simulated && operation.equals("searchAchievements")) return search.handle(req);
                Response publicResult = archive.handle(req);
                if (publicResult.status() == 404 &&
                    Set.of("getAchievement", "listRelatedAchievements").contains(operation)) {
                    return search.handle(req);
                }
                return publicResult;
            }
            if (DEMO_STATS.contains(operation) && !simulated) return archive.handle(req);
            if (Set.of("listFields", "listInstitutions").contains(operation) && !demoReference) return archive.handle(req);
            if (match.route().owner() == Settings.Role.CRAWL_CONTROL) return harvest.handle(req);
            return online.handle(req);
        } catch (ApiError error) {
            return Response.json(error.status(), d("code", error.code, "msg", error.getMessage()))
                .add(Map.of("Cache-Control", "no-store"));
        } catch (Exception error) {
            System.err.println("Request failed: " + error.getClass().getSimpleName());
            return Response.json(500, d("code", 50001, "msg", "Service unavailable."));
        }
    }

    public static void main(String[] args) throws Exception {
        DemoMain app = new DemoMain(Path.of(args[0]), args[1]);
        var server = PortableMain.serve(app.settings, app::handle);
        var tasks = Executors.newSingleThreadScheduledExecutor();
        tasks.scheduleWithFixedDelay(() -> {
            try {
                app.harvest.worker.crawl();
                app.harvest.worker.data();
            } catch (RuntimeException error) {
                System.err.println("Demo worker: " + error.getClass().getSimpleName());
            }
        }, 2, 2, TimeUnit.SECONDS);
        tasks.scheduleWithFixedDelay(app.online::runDailyMaintenance, 60, 3600, TimeUnit.SECONDS);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.stop(1);
            tasks.shutdownNow();
            app.harvest.close();
            app.search.close();
            app.online.close();
            app.database.close();
        }));
    }
}
