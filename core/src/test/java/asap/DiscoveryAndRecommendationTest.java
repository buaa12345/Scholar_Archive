package asap;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static asap.Json.*;
import static org.junit.jupiter.api.Assertions.*;

class DiscoveryAndRecommendationTest {
    @TempDir
    Path tempDir;

    private Store store;
    private Records records;
    private Index.Local index;
    private Discovery discovery;
    private String a1Id;
    private String a2Id;
    private String a3Id;

    private static Wire.Call call(String op, D p, D q, Auth.Actor actor) {
        Wire.Request req = new Wire.Request("GET", "/api/v1/test", "", Map.of(), new byte[0], "127.0.0.1");
        return new Wire.Call(req, op, "tr-test", p, q, d(), Map.of(), actor);
    }

    @BeforeEach
    void setUp() {
        store = new Store.Filesystem(tempDir.resolve("store"));
        records = new Records(store, null);
        index = new Index.Local(store);
        discovery = new Discovery(store, records, index);

        store.save("fields", "F08", d("fieldId", "F08", "name", "工程与信息科学", "parentId", null));
        store.save("fields", "F0812", d("fieldId", "F0812", "name", "计算机科学与技术", "parentId", "F08"));
        store.save("fields", "F0830", d("fieldId", "F0830", "name", "环境科学与工程", "parentId", "F08"));

        store.save("institutions", "I001", d("institutionId", "I001", "name", "示例大学"));
        store.save("institutions", "I002", d("institutionId", "I002", "name", "开放研究院"));

        store.save("scholars", Records.LIN, d(
            "scholarId", Records.LIN, "name", "Lin Wei（林薇）", "title", "Professor",
            "orcid", "https://orcid.org/0000-0002-1825-0097", "orcidPublic", true,
            "institutionIds", List.of("I001"), "fieldIds", List.of("F0812"), "isPublic", true, "updatedAt", "2026-10-01 00:00:00"
        ));
        store.save("scholars", Records.HU, d(
            "scholarId", Records.HU, "name", "Hu Ning（胡宁）", "title", "Researcher",
            "orcid", null, "orcidPublic", false,
            "institutionIds", List.of("I002"), "fieldIds", List.of("F0830"), "isPublic", true, "updatedAt", "2026-10-01 00:00:00"
        ));
        store.save("portals", "P-LIN", d(
            "portalId", "P-LIN", "scholarId", Records.LIN, "bindingStatus", "CLAIMED",
            "accountId", "acct-lin", "biography", "Graph systems researcher", "hiddenAchievements", List.of()
        ));
        store.save("portals", "P-HU", d(
            "portalId", "P-HU", "scholarId", Records.HU, "bindingStatus", "UNCLAIMED", "accountId", null
        ));

        D r1 = records.publishGoverned(d(
            "type", "PAPER", "title", "知识图谱与分布式检索框架", "year", 2025,
            "abstractText", "Distributed graph search and neural retrieval benchmark",
            "authors", List.of(d("scholarId", Records.LIN, "name", "Lin Wei（林薇）"), d("scholarId", Records.HU, "name", "Hu Ning（胡宁）")),
            "institutions", List.of("I001"), "fields", List.of("F0812"),
            "paper", d("doi", "10.1000/a1", "publicationYear", 2025, "citationCount", 42, "keywords", List.of("知识图谱", "graph search")),
            "source", d("name", "OpenAlex"), "isSimulated", false
        ), null, "seed").record();
        D r2 = records.publishGoverned(d(
            "type", "PAPER", "title", "Graph Search Optimization for Knowledge Graphs", "year", 2024,
            "abstractText", "Low-latency retrieval over distributed graph indices",
            "authors", List.of(d("scholarId", Records.LIN, "name", "Lin Wei（林薇）")),
            "institutions", List.of("I001", "I002"), "fields", List.of("F0812"),
            "paper", d("doi", "10.1000/a2", "publicationYear", 2024, "citationCount", 15, "keywords", List.of("graph search")),
            "source", d("name", "DBLP"), "isSimulated", false
        ), null, "seed").record();
        D r3 = records.publishGoverned(d(
            "type", "PATENT", "title", "Environmental Sensor Calibration", "year", 2023,
            "abstractText", "Hardware calibration for air quality sensors",
            "authors", List.of(d("scholarId", Records.HU, "name", "Hu Ning（胡宁）")),
            "institutions", List.of("I002"), "fields", List.of("F0830"),
            "patent", d("patentNumber", "CN999", "applicationDate", "2023-01-01"),
            "source", d("name", "Authorized Patent"), "isSimulated", true
        ), null, "seed").record();

        a1Id = r1.s("achievementId");
        a2Id = r2.s("achievementId");
        a3Id = r3.s("achievementId");

        index.apply(List.of(
            new Index.Mutation(a1Id, r1.n("version"), r1),
            new Index.Mutation(a2Id, r2.n("version"), r2),
            new Index.Mutation(a3Id, r3.n("version"), r3)
        ));
    }

    @Test
    void searchFiltersSortingFacetsAndIndexLifecycle() {
        // Parent field F08 expands to F0812 + F0830
        D allInParent = (D) discovery.run(call("searchAchievements", d(), d("fieldIds", List.of("F08"), "sort", "citations_desc"), null)).value();
        assertEquals(3L, allInParent.n("total"));
        assertEquals(a1Id, allInParent.rows("list").get(0).s("achievementId"));
        assertNotNull(allInParent.o("facets").rows("types"));
        assertFalse(allInParent.o("facets").rows("fields").isEmpty());
        assertFalse(allInParent.o("facets").rows("authors").isEmpty());

        // Exact fieldBucket + dataScope REAL + year range + relevance sort + coauthorIds
        D filtered = (D) discovery.run(call("searchAchievements", d(), d(
            "q", "graph", "fieldBucket", "F0812", "dataScope", "REAL",
            "yearFrom", 2024, "yearTo", 2025, "sources", List.of("OpenAlex", "DBLP"),
            "coauthorIds", List.of("S-LIN"), "authorName", "Lin", "sort", "relevance", "includeFacets", false
        ), null)).value();
        assertEquals(2L, filtered.n("total"));
        assertEquals(a2Id, filtered.rows("list").get(0).s("achievementId")); // title contains "graph"
        assertNull(filtered.get("facets"));

        // SIMULATED scope & year_desc
        D simOnly = (D) discovery.run(call("searchAchievements", d(), d("dataScope", "SIMULATED", "sort", "year_desc"), null)).value();
        assertEquals(1L, simOnly.n("total"));
        assertEquals(a3Id, simOnly.rows("list").get(0).s("achievementId"));

        // Index.Local versions, after cursor, and withdraw
        var versions = index.versions(List.of(a1Id, "A-missing"));
        assertTrue(versions.containsKey(a1Id));
        assertFalse(versions.containsKey("A-missing"));
        assertEquals(2, index.after("", 2).size());

        index.withdraw(a3Id, 99);
        D afterWithdraw = (D) discovery.run(call("searchAchievements", d(), d("dataScope", "SIMULATED"), null)).value();
        assertEquals(0L, afterWithdraw.n("total"));
    }

    @Test
    void pageWindowKeepsExactTotalsAndFreshFacetLabels() {
        for(String sort:List.of("relevance","updated_desc","year_desc","citations_desc")){
            D query=d("sort",sort,"pageSize",1,"page",2);
            D page=index.search(query,discovery);
            var full=Discovery.filtered(store.all("searchIndex"),query,Set.of(),true);
            assertEquals(3,page.n("total"));
            assertEquals(full.get(1).s("achievementId"),page.rows("list").get(0).s("achievementId"));
            assertEquals(2,page.o("facets").rows("types").get(0).n("count"));
            assertTrue(index.search(query.with("page",4),discovery).rows("list").isEmpty());
        }
        store.save("scholars",Records.LIN,d("visibility","PRIVATE","name","Hidden"));
        D page=index.search(d(),discovery);
        assertTrue(page.o("facets").rows("authors").stream().anyMatch(b->b.s("label").equals(Records.LIN)));
        String revision=store.require("meta","index").s("revision");
        index.withdraw(a1Id,100);
        assertNotEquals(revision,store.require("meta","index").s("revision"));
        index.upsert(records.achievement(a1Id));
        assertEquals(2,index.search(d(),discovery).n("total"));
        store.delete("searchIndex",a2Id);
        assertEquals(1,index.search(d(),discovery).n("total"));
    }

    @Test
    void detailSuggestionsDirectoryPortalsFieldsAndInstitutions() {
        // Detail
        D detail = (D) discovery.run(call("getAchievement", d("achievementId", a1Id), d(), null)).value();
        assertEquals("PAPER", detail.s("type"));

        // Suggest TITLE, AUTHOR, and mixed
        D titleSug = (D) discovery.run(call("suggestSearch", d(), d("q", "Graph", "kind", "TITLE", "limit", 5), null)).value();
        assertFalse(titleSug.rows("suggestions").isEmpty());
        D authorSug = (D) discovery.run(call("suggestSearch", d(), d("q", "Lin", "kind", "AUTHOR"), null)).value();
        assertTrue(authorSug.rows("suggestions").stream().anyMatch(s -> s.s("kind").equals("AUTHOR")));

        // Scholar directory by ORCID and keyword
        D byOrcid = (D) discovery.run(call("listScholars", d(), d("q", "https://orcid.org/0000-0002-1825-0097"), null)).value();
        assertEquals(1L, byOrcid.n("total"));
        assertEquals("CLAIMED", byOrcid.rows("list").get(0).s("bindingStatus"));

        D byInstLabel = (D) discovery.run(call("listScholars", d(), d("q", "Example University"), null)).value();
        assertEquals(1L, byInstLabel.n("total"));

        // Portal view with viewerContext and hidden achievements
        Auth.Actor scholarActor = new Auth.Actor("acct-other", "SCHOLAR", "j1", "f1", d());
        D huPortal = (D) discovery.run(call("getScholarPortal", d("scholarId", "S-HU"), d(), scholarActor)).value();
        assertTrue(huPortal.o("viewerContext").b("canClaim"));
        assertEquals(2L, huPortal.o("achievementCounts").n("total"));

        store.save("portals", "P-LIN", store.require("portals", "P-LIN").with("hiddenAchievements", List.of(a2Id)));
        D linRecords = (D) discovery.run(call("listScholarAchievements", d("scholarId", Records.LIN), d(), null)).value();
        assertEquals(1L, linRecords.n("total"));

        // Fields tree & institutions search
        D fieldsTree = (D) discovery.run(call("listFields", d(), d("includeChildren", true), null)).value();
        assertEquals(1, fieldsTree.rows("list").size());
        assertEquals(2, fieldsTree.rows("list").get(0).rows("children").size());

        D insts = (D) discovery.run(call("listInstitutions", d(), d("q", "Open Research"), null)).value();
        assertEquals(1L, insts.n("total"));

        // Unknown op
        assertThrows(ApiError.class, () -> discovery.run(call("unknownOp", d(), d(), null)));
    }

    @Test
    void recommendationsScoreContentContributorsFieldsAndCitations() {
        D origin = store.require("achievements", a1Id);
        List<D> all = records.published();
        D rec = Recommendations.related(origin, all, Set.of(Records.LIN, Records.HU), 5);
        assertEquals("related-content-1", rec.s("algorithmVersion"));
        assertEquals(2, rec.rows("items").size());
        // a2 shares content, contributor (LIN), and field (F0812) -> must rank ahead of a3 (shares only contributor HU)
        assertEquals(a2Id, rec.rows("items").get(0).s("achievementId"));
        List<String> reasonsTop = rec.rows("explanations").get(0).ids("reasons");
        assertTrue(reasonsTop.contains("CONTENT_SIMILARITY"));
        assertTrue(reasonsTop.contains("SHARED_CONTRIBUTORS"));
        assertTrue(reasonsTop.contains("SHARED_FIELDS"));

        // Also test via Discovery listRelatedAchievements
        D viaApi = (D) discovery.run(call("listRelatedAchievements", d("achievementId", a1Id), d("limit", 1), null)).value();
        assertEquals(1, viaApi.rows("items").size());
        assertEquals(a2Id, viaApi.rows("items").get(0).s("achievementId"));

        // Unrelated record with no overlap is omitted
        D isolated = d(
            "achievementId", "A-ISO", "type", "AWARD", "title", "Completely Distinct Music Prize",
            "abstractText", "", "authors", List.of(), "fields", List.of("F-NONE"), "award", d("awardName", "X")
        );
        D isoRec = Recommendations.related(isolated, all, Set.of(Records.LIN, Records.HU), 5);
        assertTrue(isoRec.rows("items").isEmpty());
    }
}
