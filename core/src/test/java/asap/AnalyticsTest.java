package asap;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static asap.Json.*;
import static org.junit.jupiter.api.Assertions.*;

class AnalyticsTest {
    @TempDir
    Path tempDir;

    private Store store;
    private Records records;
    private Discovery discovery;
    private Analytics analytics;

    @BeforeEach
    void setUp() {
        store = new Store.Filesystem(tempDir.resolve("store"));
        records = new Records(store, null);
        discovery = new Discovery(store, records, new Index.Local(store));
        analytics = discovery.analytics;

        store.save("fields", "F08", d("fieldId", "F08", "name", "Engineering", "version", 1));
        store.save("fields", "F0812", d("fieldId", "F0812", "name", "Computer Science", "parentId", "F08", "version", 1));
        store.save("fields", "F0830", d("fieldId", "F0830", "name", "Environmental Science", "parentId", "F08", "version", 1));
        store.save("institutions", "I001", d("institutionId", "I001", "name", "Alpha University"));
        store.save("institutions", "I002", d("institutionId", "I002", "name", "Beta Institute"));
        store.save("institutions", "I003", d("institutionId", "I003", "name", "Gamma Lab"));

        store.save("scholars", "S-1", d("scholarId", "S-1", "name", "Alice", "institutionIds", List.of("I001"), "isPublic", true));
        store.save("scholars", "S-2", d("scholarId", "S-2", "name", "Bob", "institutionIds", List.of("I002"), "isPublic", true));
        store.save("scholars", "S-3", d("scholarId", "S-3", "name", "Carol", "institutionIds", List.of("I003"), "isPublic", true));
        records.initializeClassification();

        // 2023 (previous window): 2 CS papers
        publishPaper("P23-1", 2023, List.of("S-1", "S-2"), List.of("I001", "I002"), List.of("F0812"), List.of("Signal Lattice", "Graph Atlas"), 10, "DS-A", "r1");
        publishPaper("P23-2", 2023, List.of("S-1"), List.of("I001"), List.of("F0812"), List.of("Signal Lattice"), 5, "DS-A", "r1");

        // 2024 (current window): 3 CS papers + 1 Env patent + 1 undated award
        publishPaper("P24-1", 2024, List.of("S-1", "S-2"), List.of("I001", "I002"), List.of("F0812"), List.of("Signal Lattice", "Graph Atlas"), 4, "DS-A", "r1");
        publishPaper("P24-2", 2024, List.of("S-2", "S-3"), List.of("I002", "I003"), List.of("F0812"), List.of("Signal Lattice", "Neural Index"), 2, "DS-A", "r1");
        publishPaper("P24-3", 2024, List.of("S-1", "S-3"), List.of("I001"), List.of("F0812"), List.of("Signal Lattice"), 3, "DS-A", "r1");

        records.publishGoverned(d(
            "type", "PATENT", "title", "Env Patent 2024", "year", 2024,
            "authors", List.of(d("scholarId", "S-2", "name", "Bob")),
            "institutions", List.of("I002"), "fields", List.of("F0830"),
            "patent", d("patentNumber", "CN2024-1", "applicationDate", "2024-03-01"),
            "source", d("name", "DS-A"), "_analyticsSourceId", "DS-A", "_analyticsSourceRule", "r1", "isSimulated", true
        ), null, "seed");

        records.publishGoverned(d(
            "type", "AWARD", "title", "Undated Award",
            "authors", List.of(d("scholarId", "S-3", "name", "Carol")),
            "institutions", List.of("I003"), "fields", List.of("F0830"),
            "award", d("awardName", "Merit"),
            "source", d("name", "DS-A"), "_analyticsSourceId", "DS-A", "_analyticsSourceRule", "r1", "isSimulated", true
        ), null, "seed");
    }

    private void publishPaper(String title, int year, List<String> scholarIds, List<String> instIds, List<String> fieldIds,
                              List<String> keywords, int citations, String sourceId, String rule) {
        var authors = scholarIds.stream().map(id -> d("scholarId", id, "name", id)).toList();
        records.publishGoverned(d(
            "type", "PAPER", "title", title, "year", year,
            "authors", authors, "institutions", instIds, "fields", fieldIds,
            "paper", d("publicationYear", year, "citationCount", citations, "keywords", keywords),
            "source", d("name", sourceId), "_analyticsSourceId", sourceId, "_analyticsSourceRule", rule, "isSimulated", true
        ), null, "seed");
    }

    @Test
    void contractDefaultReusesTheSnapshotWithoutMutatingTheDashboard(){
        analytics.warm();
        D saved=store.find("statsSnapshot","dashboard").with("asOf","2024-04-12 10:00:00");
        store.save("statsSnapshot","dashboard",saved);
        D overview=analytics.report("getStatsOverview",d("dataScope","ALL"));
        assertEquals(saved.s("asOf"),overview.s("asOf"));
        assertEquals("ALL",overview.o("filters").s("dataScope"));
        assertFalse(overview.containsKey("fields"));
        D dashboard=analytics.report("getStatsDashboard",d("dataScope","ALL","pageSize",12,"fieldPage",1));
        assertEquals(saved.s("asOf"),dashboard.s("asOf"));
        assertFalse(dashboard.o("fields").rows("list").isEmpty());
        assertEquals(0,analytics.report("getStatsOverview",d("dataScope","REAL")).n("achievementCount"));
    }

    @Test
    void dashboardOverviewRankingsAndWarmCache() {
        analytics.warm();
        D dash = analytics.report("getStatsDashboard", d());
        assertEquals(7L, dash.n("achievementCount"));
        assertEquals(3L, dash.n("scholarCount"));
        assertEquals(3L, dash.n("institutionCount"));
        assertEquals(24L, dash.n("paperCitationCount"));
        assertEquals(1L, dash.n("undatedCount"));

        // Second warm with same revision reuses persisted snapshot
        analytics.warm();
        assertEquals(dash.s("dataVersion"), store.find("statsSnapshot", "dashboard").s("dataVersion"));

        // Tied ranking (1, 1, 3): I001 has 4, I002 has 4, I003 has 2
        D instStats = analytics.report("getInstitutionStats", d());
        List<D> ranks = instStats.rows("list");
        assertEquals(1L, ranks.get(0).n("rank"));
        assertEquals(1L, ranks.get(1).n("rank"));
        assertEquals(3L, ranks.get(2).n("rank"));

        // Filter institution stats by q
        D betaOnly = analytics.report("getInstitutionStats", d("q", "Beta"));
        assertEquals(1L, betaOnly.n("total"));
        assertEquals("I002", betaOnly.rows("list").get(0).s("institutionId"));

        // Overview and field stats via Wire.Call
        Wire.Request req = new Wire.Request("GET", "/api/v1/stats/overview", "", Map.of(), new byte[0], "127.0.0.1");
        D overview = (D) analytics.run(new Wire.Call(req, "getStatsOverview", "tr", d(), d("yearFrom", 2024, "yearTo", 2024), d(), Map.of(), null)).value();
        assertEquals(4L, overview.n("achievementCount"));

        D fieldStats = analytics.report("getFieldStats", d("yearFrom", 2024, "yearTo", 2024));
        assertEquals(2L, fieldStats.n("total"));
    }

    @Test
    void hotTopicsComparableKeywordFilterAndIncomparableGuards() {
        // Comparable 2024 vs 2023
        D hot = analytics.report("getHotTopics", d("yearFrom", 2024, "yearTo", 2024));
        assertEquals("COMPARABLE", hot.s("comparison"));
        D csField = hot.rows("fields").stream().filter(f -> f.s("fieldId").equals("F0812")).findFirst().orElseThrow();
        assertEquals(2L, csField.n("previousCount"));
        assertEquals(3L, csField.n("currentCount"));
        assertEquals(50.0, ((Number) csField.get("growthPercent")).doubleValue(), 0.01);

        D envField = hot.rows("fields").stream().filter(f -> f.s("fieldId").equals("F0830")).findFirst().orElseThrow();
        assertEquals("NO_BASELINE", envField.s("comparison"));
        assertNull(envField.get("growthPercent"));
        assertFalse(hot.rows("cooccurrences").isEmpty());

        // Single normalized keyword filter
        D kwHot = analytics.report("getHotTopics", d("yearFrom", 2024, "yearTo", 2024, "keyword", "  Signal   Lattice "));
        assertEquals(1, kwHot.rows("topics").size());
        assertEquals("signal lattice", kwHot.rows("topics").get(0).s("text"));
        assertEquals(3L, kwHot.rows("topics").get(0).n("currentCount"));
        assertFalse(kwHot.rows("cooccurrences").isEmpty());

        // WINDOW_MISMATCH (non-adjacent previous window)
        D mismatch = analytics.report("getHotTopics", d("yearFrom", 2024, "yearTo", 2024, "previousYearFrom", 2021, "previousYearTo", 2021));
        assertEquals("WINDOW_MISMATCH", mismatch.s("comparison"));

        // NO_BASELINE (previous window 2022 has 0 records)
        D noBase = analytics.report("getHotTopics", d("yearFrom", 2023, "yearTo", 2023));
        assertEquals("NO_BASELINE", noBase.s("comparison"));

        // Invalid previous window params
        assertThrows(ApiError.class, () -> analytics.report("getHotTopics", d("yearFrom", 2024, "yearTo", 2024, "previousYearFrom", 2023)));

        // RULE_CHANGED
        publishPaper("Rule Change 2024", 2024, List.of("S-1"), List.of("I001"), List.of("F0812"), List.of("Signal Lattice"), 1, "DS-A", "r2");
        assertEquals("RULE_CHANGED", analytics.report("getHotTopics", d("yearFrom", 2024, "yearTo", 2024)).s("comparison"));

        // SOURCE_COVERAGE_CHANGED
        publishPaper("Source Change 2024", 2024, List.of("S-1"), List.of("I001"), List.of("F0812"), List.of("Signal Lattice"), 1, "DS-B", "r1");
        assertEquals("SOURCE_COVERAGE_CHANGED", analytics.report("getHotTopics", d("yearFrom", 2024, "yearTo", 2024)).s("comparison"));
    }

    @Test
    void coauthorNetworkCommunitiesTruncationAndErrors() {
        // Missing scholarId and fieldId -> 40001
        assertThrows(ApiError.class, () -> analytics.report("getCoauthorNetwork", d()));
        // Unknown scholar -> 40401
        assertThrows(ApiError.class, () -> analytics.report("getCoauthorNetwork", d("scholarId", "S-NOPE")));

        // Full field graph
        D net = analytics.report("getCoauthorNetwork", d("fieldId", "F0812"));
        assertEquals(3, net.rows("nodes").size());
        assertEquals(3, net.rows("edges").size());
        assertFalse(net.b("truncated"));
        // S-1 & S-2 coauthored 2 papers (P23-1, P24-1)
        D edge12 = net.rows("edges").stream()
            .filter(e -> e.s("sourceScholarId").equals("S-1") && e.s("targetScholarId").equals("S-2"))
            .findFirst().orElseThrow();
        assertEquals(2L, edge12.n("weight"));

        // Focus scholar + truncation limit=2
        D truncated = analytics.report("getCoauthorNetwork", d("scholarId", "S-1", "limit", 2));
        assertEquals(2, truncated.rows("nodes").size());
        assertEquals(3L, truncated.n("nodeTotal"));
        assertTrue(truncated.b("truncated"));

        // Unknown op & missing related target
        assertThrows(ApiError.class, () -> analytics.report("badOp", d()));
        assertThrows(ApiError.class, () -> analytics.related("A-NOPE", 5));
    }
}
