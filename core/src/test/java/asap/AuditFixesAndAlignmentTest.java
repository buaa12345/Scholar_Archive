package asap;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;

import static asap.Json.*;
import static org.junit.jupiter.api.Assertions.*;

class AuditFixesAndAlignmentTest {
    @Test void remotePurgeSurvivesTemporaryFailureAndLocalOnlyRestart(){
        var remote=new ObjectsStore(){
            int attempts;
            public void put(String key,byte[] data,String type){}
            public byte[] get(String key){throw ApiError.missing();}
            public void delete(String key){
                assertEquals("obs/materials/M1",key);
                if(++attempts==1)throw ApiError.unavailable();
            }
        };
        var mixed=new Evidence(store,records,new ObjectsStore.Materials(objects,remote,false),auth,settings,null);
        store.save("material","M1",d("materialId","M1","status","AVAILABLE","uploadedAt","2020-01-01 00:00:00",
            "objectKey","obs/materials/M1"));
        assertEquals(1,mixed.cleanupExpiredMaterials(Auth.epoch(),180));
        assertEquals("PURGED",store.require("material","M1").s("status"));
        assertEquals(0,evidence.cleanupExpiredMaterials(Auth.epoch(),180));
        assertNotNull(store.find("materialPurge","M1"));
        assertEquals(0,mixed.cleanupExpiredMaterials(Auth.epoch(),180));
        assertNull(store.find("materialPurge","M1"));
        assertEquals(2,remote.attempts);
    }
    @TempDir
    Path tempDir;

    private Store store;
    private ObjectsStore objects;
    private Settings settings;
    private Auth auth;
    private Records records;
    private Governance governance;
    private Evidence evidence;
    private Harvest harvest;
    private Changes changes;
    private Analytics analytics;

    @BeforeEach
    void setUp() {
        store = new Store.Filesystem(tempDir.resolve("store"));
        objects = new ObjectsStore.Local(tempDir.resolve("objects"));
        settings = new Settings(
            Settings.Role.ONLINE,
            tempDir,
            tempDir,
            tempDir.resolve("openapi.json"),
            false, false, false,
            "127.0.0.1", 4331,
            "", "", "",
            "", "asap-achievements-v1", "", "",
            "file", "", "", "", "",
            "", "",
            false, "", "",
            true
        );
        auth = new Auth(store, settings, Auth.PORTABLE);
        records = new Records(store, settings);
        governance = new Governance(store, records);
        evidence = new Evidence(store, records, objects, auth, settings, (id, to, code) -> {});
        harvest = new Harvest(store, objects, auth, settings);
        changes = new Changes(store, records, evidence, auth);
        analytics = new Discovery(store, records, new Index.Local(store)).analytics;

        store.save("fields", "F0812", d("fieldId", "F0812", "name", "Computer Science"));
        store.save("fields", "F-OTHER", d("fieldId", "F-OTHER", "name", "Other"));
        governance.ensureKeys();
    }

    @Test
    void a01LeadingArticleAndDifferentDoiDuplicatesAreRecalled() {
        D source = d("sourceId", "DS-TEMPLATE", "name", "Authorized Template", "supportedTypes", List.of("PAPER"),
            "enabled", true, "licenseSummary", "Test", "whitelistStatus", "APPROVED");
        D first = d("type", "PAPER", "title", "Knowledge Graph Embedding for Scholarly Retrieval",
            "sourceIdentifier", "REC-1", "authors", List.of("Alice Chen", "Bob Li"),
            "paper", d("publicationYear", 2025, "journalOrConference", "Journal of Information Science"));
        var firstOut = governance.process(first, source, "raw#1", "import", "", "", "", d());
        assertEquals("INSERTED", firstOut.action());

        // A01 repro: leading English article "A " shifts the 4-char prefix, yet score >= 0.75
        D withArticle = d("type", "PAPER", "title", "A Knowledge Graph Embedding for Scholarly Retrieval",
            "sourceIdentifier", "REC-2", "authors", List.of("Alice Chen", "Bob Li"),
            "paper", d("publicationYear", 2025, "journalOrConference", "Journal of Information Science"));
        var articleOut = governance.process(withArticle, source, "raw#2", "import", "", "", "", d());
        assertEquals("QUARANTINED", articleOut.action());
        assertEquals("DUPLICATE_REVIEW", articleOut.issue().s("issueType"));
        assertTrue(articleOut.issue().ids("candidateAchievementIds").contains(firstOut.record().s("achievementId")));

        // Different DOI with identical title & authors must NOT be auto-merged, must be sent to manual review
        D doiA = d("type", "PAPER", "title", "Distributed Index Reconciliation in Academic Archives",
            "sourceIdentifier", "REC-3", "authors", List.of("Carol Wu"),
            "paper", d("publicationYear", 2025, "doi", "10.1000/asap.1001", "journalOrConference", "VLDB"));
        var doiAOut = governance.process(doiA, source, "raw#3", "import", "", "", "", d());
        assertEquals("INSERTED", doiAOut.action());

        D doiB = d("type", "PAPER", "title", "Distributed Index Reconciliation in Academic Archives",
            "sourceIdentifier", "REC-4", "authors", List.of("Carol Wu"),
            "paper", d("publicationYear", 2025, "doi", "10.1000/asap.2002", "journalOrConference", "VLDB"));
        var doiBOut = governance.process(doiB, source, "raw#4", "import", "", "", "", d());
        assertEquals("QUARANTINED", doiBOut.action());
        assertEquals("DUPLICATE_REVIEW", doiBOut.issue().s("issueType"));
        List<D> scores = doiBOut.issue().rows("candidateScores");
        assertFalse(scores.isEmpty());
        assertTrue(scores.get(0).b("strongKeyConflict"));
        assertEquals("MANUAL_REVIEW", scores.get(0).s("recommendation"));
    }

    @Test
    void a02PurgedOrMissingEvidenceMaterialIsRejected() {
        String mid = "M-PURGE-TEST";
        String objKey = "materials/" + mid;
        objects.put(objKey, "%PDF-1.4\ntest".getBytes(StandardCharsets.UTF_8), "application/pdf");
        store.save("material", mid, d("materialId", mid, "fileName", "proof.pdf", "size", 13,
            "mediaType", "application/pdf", "status", "AVAILABLE", "materialType", "INSTITUTION_PROOF",
            "uploadedAt", "2024-01-01T00:00:00Z", "objectKey", objKey, "accountId", "acct-1", "scholarId", "S1"));

        // Available material passes validation
        assertEquals(1, evidence.materials("acct-1", "S1", List.of(mid), "").size());

        // Retention cleanup purges the expired unattached material
        long nowEpoch = 1798500000L; // 2026-12-28
        int purged = evidence.cleanupExpiredMaterials(nowEpoch, 180);
        assertEquals(1, purged);
        assertEquals("PURGED", store.require("material", mid).s("status"));

        // Purged material must now be rejected before submission
        ApiError err = assertThrows(ApiError.class, () -> evidence.materials("acct-1", "S1", List.of(mid), ""));
        assertEquals(40002, err.code);

        // Missing binary even if metadata says AVAILABLE must also be rejected
        String mid2 = "M-MISSING-BIN";
        store.save("material", mid2, d("materialId", mid2, "fileName", "missing.pdf", "size", 10,
            "mediaType", "application/pdf", "status", "AVAILABLE", "materialType", "INSTITUTION_PROOF",
            "uploadedAt", time(), "objectKey", "materials/does-not-exist", "accountId", "acct-1", "scholarId", "S1"));
        ApiError err2 = assertThrows(ApiError.class, () -> evidence.materials("acct-1", "S1", List.of(mid2), ""));
        assertEquals(40002, err2.code);
    }

    @Test
    void a03AuditLogsSupportOperatorIdAndDateRangeFiltering() {
        var req = new Wire.Request("POST", "/api/v1/test", "", Map.of(), new byte[0], "127.0.0.1");
        var adminActor = new Auth.Actor("acct-admin-1", "ADMIN", "admin", "", d());
        auth.audit(new Wire.Call(req, "testOp", "tr_1", d(), d(), d(), Map.of(), adminActor),
            "CLAIM_REVIEW", "CLAIM_APPLICATION", "CL-100", "APPROVE");
        store.save("audit", "AU-OLD", d("logId", "AU-OLD", "actorAccountId", "acct-old", "actorRole", "ADMIN",
            "action", "LOGIN", "targetType", "ACCOUNT", "targetId", "acct-old", "result", "SUCCESS",
            "createdAt", "2025-05-01T10:00:00Z"));

        // Non-existent operator + 2001 cutoff must return 0 records
        var emptyCall = new Wire.Call(req, "listAuditLogs", "tr_2", d(),
            d("operatorId", "non-existent-op", "createdTo", "2001-12-31"), d(), Map.of(), adminActor);
        D emptyRes = (D) changes.run(emptyCall).value();
        assertEquals(0L, emptyRes.n("total"));

        // Filtering by operatorId returns only matching operator and exposes operatorId/operatorRole
        var opCall = new Wire.Call(req, "listAuditLogs", "tr_3", d(),
            d("operatorId", "acct-admin-1"), d(), Map.of(), adminActor);
        D opRes = (D) changes.run(opCall).value();
        assertEquals(1L, opRes.n("total"));
        D row = opRes.rows("list").get(0);
        assertEquals("acct-admin-1", row.s("operatorId"));
        assertEquals("ADMIN", row.s("operatorRole"));

        // Filtering by createdFrom/createdTo isolates the 2025 record
        var dateCall = new Wire.Call(req, "listAuditLogs", "tr_4", d(),
            d("createdFrom", "2025-05-01", "createdTo", "2025-05-01"), d(), Map.of(), adminActor);
        D dateRes = (D) changes.run(dateCall).value();
        assertEquals(1L, dateRes.n("total"));
        assertEquals("AU-OLD", dateRes.rows("list").get(0).s("logId"));
    }

    @Test
    void a04CrawlTasksSupportDateFilterAndStablePagination() {
        for (int i = 1; i <= 51; i++) {
            String tid = String.format(Locale.ROOT, "T-2025-%03d", i);
            store.save("tasks", tid, d("taskId", tid, "sourceId", "DS-TEMPLATE", "mode", "FULL",
                "status", "SUCCEEDED", "phase", "COMPLETED", "progress", 100, "version", 1,
                "createdAt", String.format(Locale.ROOT, "2025-06-%02dT10:00:00Z", (i % 28) + 1),
                "finishedAt", "2025-06-28T12:00:00Z", "indexedCount", 10));
        }
        var req = new Wire.Request("GET", "/api/v1/admin/crawl-tasks", "", Map.of(), new byte[0], "127.0.0.1");
        var admin = new Auth.Actor("acct-admin", "ADMIN", "admin", "", d());

        // Querying with 2026 start date must return 0 of the 51 tasks from 2025
        D empty = (D) harvest.run(new Wire.Call(req, "listCrawlTasks", "tr_1", d(),
            d("createdFrom", "2026-01-01"), d(), Map.of(), admin)).value();
        assertEquals(0L, empty.n("total"));

        // Page 2 with pageSize 20 returns 20 items and total 51 with summary
        D page2 = (D) harvest.run(new Wire.Call(req, "listCrawlTasks", "tr_2", d(),
            d("page", 2, "pageSize", 20), d(), Map.of(), admin)).value();
        assertEquals(51L, page2.n("total"));
        assertEquals(20, page2.rows("list").size());
        assertNotNull(page2.o("summary").get("summaryAsOf"));
    }

    @Test
    void b01LongAbstractImportSlicesBatchesUnderEightMiB() {
        D source = d("sourceId", "DS-TEMPLATE", "supportedTypes", List.of("PAPER"));
        String longAbstract = "x".repeat(12_000);
        var rows = new ArrayList<D>();
        for (int i = 0; i < 900; i++) {
            rows.add(d("type", "PAPER", "title", "Long Abstract Paper " + i,
                "sourceIdentifier", "LONG-" + i, "authors", List.of("Author " + i),
                "abstractText", longAbstract, "paper", d("publicationYear", 2025)));
        }
        byte[] payload = Json.bytes(rows);
        assertTrue(payload.length > 10 * 1024 * 1024, "Test payload should exceed 10 MiB");

        var part = new Wire.Part("file", "long-abstracts.json", "application/json", payload);
        ImportFiles.Staged staged = ImportFiles.stage(part, "imports/IM-LONG", source, objects);
        assertEquals(900, staged.count());
        assertTrue(staged.batches() >= 2, "Payload > 10 MiB must be split into multiple <= 8 MiB batches");
        for (int b = 0; b < staged.batches(); b++) {
            byte[] batchBytes = objects.get(ImportFiles.batchKey("imports/IM-LONG", b));
            assertTrue(batchBytes.length <= ImportFiles.MAX_BATCH_BYTES,
                "Batch " + b + " exceeded 8 MiB: " + batchBytes.length);
        }
    }

    @Test
    void b02TruncatedLiveTaskPersistsBacklogCursorWithoutAdvancingWatermark() {
        String scopeKey = "scope-test-b02";
        store.save("watermarks", scopeKey, d("sourceWatermark", 1700000000000L, "confirmedAt", "2025-01-01T00:00:00Z"));
        store.save("tasks", "T-TRUNC", d("taskId", "T-TRUNC", "sourceId", "DS-OPENALEX", "mode", "INCREMENTAL",
            "status", "RUNNING", "requested", true, "phase", "INDEXING", "version", 1, "scopeKey", scopeKey,
            "fetchBatches", 1, "governBatch", 1, "indexBatch", 1, "quarantinedCount", 0,
            "truncated", true, "nextCursor", "cursor_abc_123", "sourceWatermark", 1750000000000L));

        var worker = new HarvestWorker(harvest, records, new Index.Local(store), changes);
        assertTrue(worker.data());

        D wm = store.require("watermarks", scopeKey);
        assertEquals(1700000000000L, wm.n("sourceWatermark"));
        assertTrue(wm.b("hasBacklog"));
        assertEquals("cursor_abc_123", wm.s("resumeCursor"));
        assertTrue(store.require("tasks", "T-TRUNC").b("hasBacklog"));

        // Follow-up task finishing without truncation clears backlog and advances watermark
        store.save("tasks", "T-DONE", d("taskId", "T-DONE", "sourceId", "DS-OPENALEX", "mode", "INCREMENTAL",
            "status", "RUNNING", "requested", true, "phase", "INDEXING", "version", 1, "scopeKey", scopeKey,
            "fetchBatches", 1, "governBatch", 1, "indexBatch", 1, "quarantinedCount", 0,
            "truncated", false, "nextCursor", "", "sourceWatermark", 1760000000000L));
        assertTrue(worker.data());

        D wmDone = store.require("watermarks", scopeKey);
        assertEquals(1760000000000L, wmDone.n("sourceWatermark"));
        assertFalse(wmDone.b("hasBacklog"));
        assertEquals("", wmDone.s("resumeCursor"));
    }

    @Test
    void c01HotTopicsMonthlySmoothingAndBurstDetection() {
        Map<String, Long> months = new TreeMap<>();
        months.put("2025-01", 2L);
        months.put("2025-02", 2L);
        months.put("2025-03", 3L);
        months.put("2025-04", 2L);
        months.put("2025-05", 2L);
        months.put("2025-06", 2L);
        months.put("2025-07", 2L);
        months.put("2025-08", 3L);
        months.put("2025-09", 2L);
        months.put("2025-10", 2L);
        months.put("2025-11", 3L);
        months.put("2025-12", 18L); // sharp burst

        D ma = Analytics.monthlyAnalytics(months, 41L);
        assertEquals(12, ma.rows("monthlySeries").size());
        assertTrue(((Number) ma.get("zScore")).doubleValue() >= 2.0);
        assertTrue(ma.b("isBurst"));
        assertTrue(((Number) ma.get("heatScore")).doubleValue() > 0.0);
        assertNotNull(ma.get("growthRate6m"));
        assertTrue(((Number) ma.get("growthRate6m")).doubleValue() > 0.0);
    }

    @Test
    void c02PrecomputedTopKRecommendationsExcludeWithdrawnRecords() {
        store.save("scholars", "S1", d("scholarId", "S1", "name", "Alice", "isPublic", true));
        store.save("achievements", "A1", d("achievementId", "A1", "type", "PAPER", "title", "Graph Neural Networks for Citations",
            "abstractText", "graph neural citation analysis", "year", 2025, "isWithdrawn", false,
            "authors", List.of(d("name", "Alice", "scholarId", "S1")),
            "fields", List.of(d("fieldId", "F0812", "name", "Computer Science")),
            "paper", d("publicationYear", 2025, "keywords", List.of("graph neural networks"), "citationCount", 20)));
        store.save("achievements", "A2", d("achievementId", "A2", "type", "PAPER", "title", "Graph Neural Networks in Academic Search",
            "abstractText", "graph neural search ranking", "year", 2025, "isWithdrawn", false,
            "authors", List.of(d("name", "Alice", "scholarId", "S1")),
            "fields", List.of(d("fieldId", "F0812", "name", "Computer Science")),
            "paper", d("publicationYear", 2025, "keywords", List.of("graph neural networks"), "citationCount", 10)));
        store.save("achievements", "A3", d("achievementId", "A3", "type", "PAPER", "title", "Graph Neural Networks Withdrawn",
            "abstractText", "graph neural withdrawn", "year", 2025, "isWithdrawn", true,
            "authors", List.of(d("name", "Alice", "scholarId", "S1")),
            "fields", List.of(d("fieldId", "F0812", "name", "Computer Science")),
            "paper", d("publicationYear", 2025, "keywords", List.of("graph neural networks"), "citationCount", 99)));

        D pre = analytics.precomputeRecommendations(20);
        assertEquals(2L, pre.n("count"));
        D rel = analytics.related("A1", 5);
        List<D> items = rel.rows("items");
        assertEquals(1, items.size());
        assertEquals("A2", items.get(0).s("achievementId"));
    }

    @Test
    void c03LouvainCommunitiesSeparateTwoCliquesWithWeakBridge() {
        Map<String, Map<String, Long>> g = new LinkedHashMap<>();
        List<String> clique1 = List.of("S1", "S2", "S3", "S4");
        List<String> clique2 = List.of("S5", "S6", "S7", "S8");
        for (String u : clique1) {
            g.put(u, new TreeMap<>());
            for (String v : clique1) if (!u.equals(v)) g.get(u).put(v, 5L);
        }
        for (String u : clique2) {
            g.put(u, new TreeMap<>());
            for (String v : clique2) if (!u.equals(v)) g.get(u).put(v, 5L);
        }
        // Single weak bridge edge between S4 and S5
        g.get("S4").put("S5", 1L);
        g.get("S5").put("S4", 1L);

        Map<String, String> comms = Analytics.communities(g);
        assertEquals(8, comms.size());
        assertEquals(comms.get("S1"), comms.get("S2"));
        assertEquals(comms.get("S1"), comms.get("S3"));
        assertEquals(comms.get("S1"), comms.get("S4"));
        assertEquals(comms.get("S5"), comms.get("S6"));
        assertEquals(comms.get("S5"), comms.get("S7"));
        assertEquals(comms.get("S5"), comms.get("S8"));
        assertNotEquals(comms.get("S1"), comms.get("S5"));
    }
}
