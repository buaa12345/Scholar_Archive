package asap;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static asap.Json.*;
import static org.junit.jupiter.api.Assertions.*;

class Phase2AlignmentTest {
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

        store.save("fields", "F0812", d("fieldId", "F0812", "name", "Computer Science"));
        store.save("fields", "F0830", d("fieldId", "F0830", "name", "Environmental Science"));
        store.save("fields", "F-OTHER", d("fieldId", "F-OTHER", "name", "Other"));
        governance.ensureKeys();
    }

    @Test
    void queuedCorrectionRequiresAnotherReviewIfTheRecordChanges() {
        D source = d("sourceId", "A", "name", "Fixture", "supportedTypes", List.of("PAPER"),
            "enabled", true, "licenseSummary", "Test", "whitelistStatus", "APPROVED");
        D sample = d("type", "PAPER", "title", "Original", "sourceIdentifier", "R1",
            "authors", List.of("Alice"), "paper", d("publicationYear", 2024));
        var initial = governance.process(sample, source, "fixture", "import", "", "", "", d());
        String id = initial.record().s("achievementId");
        store.save("sources", "A", source);
        store.save("tasks", "T1", d("taskId", "T1", "sourceId", "A", "status", "SUCCEEDED"));
        store.save("governance", "G1", initial.issue().with("id", "G1", "taskId", "T1", "sourceId", "A",
            "achievementId", id, "candidate", sample, "version", 1, "status", "PENDING_REVIEW"));
        D body = d("decision", "CORRECT", "comment", "Fix title", "expectedVersion", 1,
            "correction", d("title", "Queued title"));
        var req = new Wire.Request("POST", "/api/v1/admin/governance-records/G1/resolve", "",
            Map.of("Content-Type", "application/json"), bytes(body), "127.0.0.1");
        harvest.run(new Wire.Call(req, "resolveGovernanceRecord", "test", d("id", "G1"), d(), body,
            Map.of(), new Auth.Actor("reviewer", "ADMIN", "", "", d())));
        records.publishReviewed(d("title", "Newer title"), id, "editor", "");
        var worker = new HarvestWorker(harvest, records, new Index.Local(store), new Changes(store, records, evidence, auth));
        worker.data();
        D issue = store.require("governance", "G1");
        assertEquals("PENDING_REVIEW", issue.s("status"));
        assertFalse(issue.b("resolutionPending"));
        assertTrue(issue.s("reason").contains("changed during review"));
        assertNull(store.find("governanceEvents", "G1"));
        assertEquals("Newer title", records.achievement(id).s("title"));
    }

    @Test
    void specSearch004FunctionScoreRankingAndIndexFieldStripping() {
        D boolQuery = d("bool", d(
            "filter", List.of(d("term", d("type", "PAPER"))),
            "must", List.of(d("multi_match", d("query", "knowledge graph", "fields", List.of("title^3", "authorNames", "abstractText")))),
            "must_not", List.of(d("term", d("isWithdrawn", true)))
        ));

        D ranked = Index.Css.rankingQuery(boolQuery, true, "", 2026);
        assertTrue(ranked.containsKey("function_score"));
        D fs = ranked.o("function_score");
        assertEquals("sum", fs.s("score_mode"));
        assertEquals("sum", fs.s("boost_mode"));
        assertEquals(0.45, ((Number) fs.o("query").o("bool").get("boost")).doubleValue(), 1e-6);

        List<D> functions = fs.rows("functions");
        assertEquals(4, functions.size());
        assertEquals("citationCount", functions.get(0).o("field_value_factor").s("field"));
        assertEquals("log1p", functions.get(0).o("field_value_factor").s("modifier"));
        assertEquals(0.20, ((Number) functions.get(0).get("weight")).doubleValue(), 1e-6);
        assertEquals(2026L, functions.get(1).o("gauss").o("year").n("origin"));
        assertEquals(0.15, ((Number) functions.get(1).get("weight")).doubleValue(), 1e-6);
        assertEquals("sourceAuthority", functions.get(2).o("field_value_factor").s("field"));
        assertEquals(0.10, ((Number) functions.get(2).get("weight")).doubleValue(), 1e-6);
        assertEquals("completeness", functions.get(3).o("field_value_factor").s("field"));
        assertEquals(0.10, ((Number) functions.get(3).get("weight")).doubleValue(), 1e-6);

        // Explicit sort or empty text query keeps plain bool query
        assertSame(boolQuery, Index.Css.rankingQuery(boolQuery, false, "", 2026));
        assertSame(boolQuery, Index.Css.rankingQuery(boolQuery, true, "year_desc", 2026));
        assertSame(boolQuery, Index.Css.rankingQuery(boolQuery, true, "citations_desc", 2026));

        // Authority & completeness calculations + DTO field stripping
        D record = d(
            "achievementId", "A-1",
            "type", "PAPER",
            "title", "Graph Neural Networks",
            "abstractText", "Detailed abstract",
            "year", 2025,
            "authors", List.of(d("name", "Lin Wei")),
            "institutions", List.of(d("institutionId", "I001", "name", "Example University")),
            "fields", List.of(d("fieldId", "F0812", "name", "Computer Science")),
            "paper", d("doi", "10.1000/gnn", "citationCount", 42),
            "source", d("name", "OpenAlex", "recordUrl", "urn:test:record-1"),
            "isSimulated", false
        );
        assertEquals(1.0, Index.Css.sourceAuthority(record), 1e-6);
        assertEquals(1.0, Index.Css.completeness(record), 1e-6);

        D stripped = Index.Results.withoutIndexFields(record.with("sourceAuthority", 1.0, "completeness", 1.0, "authorIds", List.of("S-1")));
        assertFalse(stripped.containsKey("sourceAuthority"));
        assertFalse(stripped.containsKey("completeness"));
        assertFalse(stripped.containsKey("authorIds"));
        assertEquals("A-1", stripped.s("achievementId"));
    }

    @Test
    void specDedup003WeightedDuplicateScoringAndGovernanceQueueDetail() {
        D sourceA = d("sourceId", "DS-A", "name", "OpenAlex", "supportedTypes", List.of("PAPER"), "licenseSummary", "CC0", "isSimulated", false);
        D sourceB = d("sourceId", "DS-B", "name", "DBLP", "supportedTypes", List.of("PAPER"), "licenseSummary", "CC0", "isSimulated", false);

        D first = d(
            "sourceIdentifier", "oa-100",
            "type", "PAPER",
            "title", "Knowledge Graph Alignment for Academic Archives",
            "year", 2025,
            "authors", List.of(d("name", "Lin Wei"), d("name", "Chen Ming")),
            "fields", List.of("F0812"),
            "paper", d("publicationYear", 2025, "journalOrConference", "IEEE TKDE"),
            "source", d("name", "OpenAlex")
        );
        Governance.Outcome inserted = governance.process(first, sourceA, "raw/1", "admin", "", "", "", d());
        assertEquals("INSERTED", inserted.action());

        // Weak duplicate: slightly varied title, overlapping authors, 1-year diff, same venue, no DOI
        D candidate = d(
            "sourceIdentifier", "dblp-100",
            "type", "PAPER",
            "title", "Knowledge Graph Alignment for Academic Archive",
            "year", 2024,
            "authors", List.of(d("name", "Lin Wei"), d("name", "Chen Ming")),
            "fields", List.of("F0812"),
            "paper", d("publicationYear", 2024, "journalOrConference", "IEEE TKDE"),
            "source", d("name", "DBLP")
        );
        Governance.Outcome dup = governance.process(candidate, sourceB, "raw/2", "admin", "", "", "", d());
        assertEquals("QUARANTINED", dup.action());
        assertNotNull(dup.issue());
        assertEquals("DUPLICATE_REVIEW", dup.issue().s("issueType"));
        assertEquals(List.of(inserted.record().s("achievementId")), dup.issue().ids("candidateAchievementIds"));

        List<D> scores = dup.issue().rows("candidateScores");
        assertEquals(1, scores.size());
        D detail = scores.get(0);
        assertEquals(inserted.record().s("achievementId"), detail.s("achievementId"));
        double score = ((Number) detail.get("score")).doubleValue();
        assertTrue(score >= 0.75 && score < 0.92, "Expected MANUAL_REVIEW score in [0.75, 0.92), got " + score);
        assertEquals(1.0, ((Number) detail.get("authorOverlap")).doubleValue(), 1e-6);
        assertEquals(0.5, ((Number) detail.get("yearSim")).doubleValue(), 1e-6);
        assertEquals(1.0, ((Number) detail.get("venueSim")).doubleValue(), 1e-6);
        assertEquals(0.0, ((Number) detail.get("doiMatch")).doubleValue(), 1e-6);
        assertEquals("MANUAL_REVIEW", detail.s("recommendation"));

        // Exact match including DOI yields 1.0 HIGH_CONFIDENCE_MERGE
        D withDoi = inserted.record().with("paper", inserted.record().o("paper").with("doi", "10.1000/exact"));
        D exactScore = Governance.duplicateScoreDetail(withDoi, withDoi);
        assertEquals(1.0, ((Number) exactScore.get("score")).doubleValue(), 1e-6);
        assertEquals("HIGH_CONFIDENCE_MERGE", exactScore.s("recommendation"));
    }

    @Test
    void liveSourcesAutoMapsSecondaryDisciplinesFromOpenAlexAndDblp() {
        assertEquals(List.of("F0830"), LiveSources.mapFields("Urban Air Quality Monitoring", List.of("Environmental Science"), List.of("carbon")));
        assertEquals(List.of("F0701"), LiveSources.mapFields("Stochastic Processes", List.of("Mathematics", "Probability"), List.of()));
        assertEquals(List.of("F1001"), LiveSources.mapFields("Clinical Oncology Biomarkers", List.of("Medicine"), List.of("immunology")));
        assertEquals(List.of("F-OTHER"), LiveSources.mapFields("Ancient Pottery Restoration", List.of("Archaeology"), List.of("ceramics")));

        D oaRow = d(
            "id", "W999",
            "display_name", "Climate Carbon Footprint Modeling",
            "publication_year", 2025,
            "publication_date", "2025-03-10",
            "updated_date", "2025-04-01T00:00:00Z",
            "cited_by_count", 18,
            "doi", "10.1000/env",
            "authorships", List.of(d("author", d("display_name", "Alice Green", "orcid", "0000-0002-1825-0097"))),
            "topics", List.of(d("display_name", "Climate Change Mitigation", "subfield", d("display_name", "Environmental Engineering"), "field", d("display_name", "Environmental Science"))),
            "concepts", List.of(d("display_name", "Sustainability")),
            "keywords", List.of(d("display_name", "Carbon Neutrality"), d("display_name", "Climate Modeling")),
            "primary_location", d("source", d("display_name", "Nature Climate Change"))
        );
        D mappedOa = LiveSources.openAlex(oaRow);
        assertEquals(List.of("F0830"), mappedOa.ids("fields"));
        assertEquals(List.of("Carbon Neutrality", "Climate Modeling"), mappedOa.o("paper").ids("keywords"));

        D dblpHit = d("info", d(
            "key", "conf/icra/2025/bot",
            "title", "Autonomous Robotics Navigation in Cluttered Spaces",
            "year", "2025",
            "venue", "ICRA",
            "authors", d("author", List.of("Bob Lee"))
        ));
        D mappedDblp = LiveSources.dblp(dblpHit);
        assertEquals(List.of("F0811"), mappedDblp.ids("fields"));
    }

    @Test
    void scheduledIncrementalHarvestRespectsIntervalAndActiveTasks() {
        store.save("sources", "DS-OPENALEX", d(
            "sourceId", "DS-OPENALEX", "name", "OpenAlex", "adapter", "openalex",
            "enabled", true, "whitelistStatus", "APPROVED", "licenseSummary", "CC0 1.0",
            "supportedTypes", List.of("PAPER")
        ));
        store.save("sources", "DS-TEMPLATE", d(
            "sourceId", "DS-TEMPLATE", "name", "Template Import", "adapter", "template",
            "enabled", true, "whitelistStatus", "APPROVED", "licenseSummary", "Local",
            "supportedTypes", List.of("PAPER")
        ));

        long t0 = 1_750_000_000L;
        List<D> firstRun = harvest.triggerScheduledIncremental(t0, 86400, List.of("DS-OPENALEX", "DS-TEMPLATE"));
        assertEquals(1, firstRun.size());
        assertEquals("DS-OPENALEX", firstRun.get(0).s("sourceId"));
        assertEquals("INCREMENTAL", firstRun.get(0).s("mode"));
        assertTrue(store.all("audit").stream().anyMatch(a -> a.s("action").equals("SCHEDULED_HARVEST_TRIGGER")));

        // Active task still pending -> must not spawn duplicate
        assertTrue(harvest.triggerScheduledIncremental(t0 + 90_000, 86400, List.of("DS-OPENALEX")).isEmpty());

        // Mark task succeeded, but interval has not elapsed -> still skipped
        D finished = firstRun.get(0).with("status", "SUCCEEDED", "phase", "COMPLETED");
        store.save("tasks", finished.s("taskId"), finished);
        assertTrue(harvest.triggerScheduledIncremental(t0 + 3600, 86400, List.of("DS-OPENALEX")).isEmpty());

        // After interval elapses -> triggers next incremental task
        List<D> secondRun = harvest.triggerScheduledIncremental(t0 + 86401, 86400, List.of("DS-OPENALEX"));
        assertEquals(1, secondRun.size());
    }

    @Test
    void acS04MaterialRetentionPurgeAndAcS05DailyAuditDigestVerification() {
        long nowEpoch = 1_780_000_000L;
        long oldClosedMs = (nowEpoch - 200L * 86400L) * 1000L;
        long recentClosedMs = (nowEpoch - 30L * 86400L) * 1000L;

        objects.put("materials/M-OLD", "%PDF-1.7 old".getBytes(StandardCharsets.US_ASCII), "application/pdf");
        objects.put("materials/M-NEW", "%PDF-1.7 new".getBytes(StandardCharsets.US_ASCII), "application/pdf");

        store.save("claims", "CL-OLD", d("claimId", "CL-OLD", "status", "APPROVED", "reviewedAt", time(oldClosedMs)));
        store.save("claims", "CL-NEW", d("claimId", "CL-NEW", "status", "APPROVED", "reviewedAt", time(recentClosedMs)));

        store.save("material", "M-OLD", d("materialId", "M-OLD", "fileName", "old.pdf", "status", "AVAILABLE",
            "objectKey", "materials/M-OLD", "attachedTo", "CL-OLD", "uploadedAt", time(oldClosedMs)));
        store.save("material", "M-NEW", d("materialId", "M-NEW", "fileName", "new.pdf", "status", "AVAILABLE",
            "objectKey", "materials/M-NEW", "attachedTo", "CL-NEW", "uploadedAt", time(recentClosedMs)));

        String ticket = "A1B2C3D4E5F6G7H8I9J0K1L2";
        String ticketHash = sha(ticket);
        store.save("materialAccess", ticketHash, d("tokenHash", ticketHash, "materialId", "M-OLD", "expires", nowEpoch + 300));

        int purged = evidence.cleanupExpiredMaterials(nowEpoch, 180);
        assertEquals(1, purged);

        // Old material purged, binary deleted, access token revoked, review record preserved
        D oldMat = store.require("material", "M-OLD");
        assertEquals("PURGED", oldMat.s("status"));
        assertTrue(oldMat.s("objectKey").isBlank());
        assertNull(store.find("materialAccess", ticketHash));
        assertNotNull(store.find("claims", "CL-OLD"));
        assertThrows(ApiError.class, () -> objects.get("materials/M-OLD"));

        // Recent material untouched
        D newMat = store.require("material", "M-NEW");
        assertEquals("AVAILABLE", newMat.s("status"));
        assertEquals("materials/M-NEW", newMat.s("objectKey"));

        // AC-S05: daily SHA-256 audit digest export & tamper detection
        String today = time().substring(0, 10);
        D manifest = auth.exportDailyAuditDigest(today, objects);
        assertEquals(today, manifest.s("date"));
        assertTrue(manifest.n("count") >= 1);
        assertEquals(64, manifest.s("sha256").length());
        assertTrue(auth.verifyDailyAuditDigest(today, objects));

        // Tamper with one audit log -> verification must fail
        D firstAudit = store.all("audit").stream().filter(a -> a.s("createdAt").startsWith(today)).findFirst().orElseThrow();
        store.save("audit", firstAudit.s("logId"), firstAudit.with("result", "TAMPERED"));
        assertFalse(auth.verifyDailyAuditDigest(today, objects));
    }
}
