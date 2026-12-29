package asap;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static asap.Json.*;
import static org.junit.jupiter.api.Assertions.*;

class GovernanceAndImportTest {
    @TempDir
    Path tempDir;

    private Store store;
    private Records records;
    private Governance governance;
    private ObjectsStore objects;
    private D sourceAll;
    private D sourceSecond;
    private D sourcePaperOnly;

    @BeforeEach
    void setUp() {
        store = new Store.Filesystem(tempDir.resolve("store"));
        records = new Records(store, null);
        governance = new Governance(store, records);
        objects = new ObjectsStore.Local(tempDir.resolve("objects"));

        store.save("fields", "F08", d("fieldId", "F08", "name", "Engineering"));
        store.save("fields", "F0812", d("fieldId", "F0812", "name", "Computer Science", "parentId", "F08"));
        store.save("fields", "F-OTHER", d("fieldId", "F-OTHER", "name", "Other"));

        store.save("institutions", "I001", d(
            "institutionId", "I001",
            "name", "Example University",
            "aliases", List.of("EXU"),
            "historicalAliases", List.of(d("name", "Old Example College", "fromYear", 1990, "toYear", 2010))
        ));
        store.save("institutions", "I002", d("institutionId", "I002", "name", "Open Institute"));

        store.save("scholars", "S-1", d(
            "scholarId", "S-1", "name", "Wang Wei (王伟)", "orcid", "https://orcid.org/0000-0002-1825-0097", "isPublic", true
        ));
        store.save("scholars", "S-2", d(
            "scholarId", "S-2", "name", "Wang Wei", "orcid", "https://orcid.org/0000-0001-5109-3700", "isPublic", true
        ));

        sourceAll = d(
            "sourceId", "DS-MAIN",
            "name", "Authorized Main",
            "supportedTypes", List.of("PAPER", "PATENT", "PROJECT", "AWARD"),
            "licenseSummary", "CC0 1.0",
            "isSimulated", false
        );
        sourceSecond = d(
            "sourceId", "DS-ALT",
            "name", "Authorized Secondary",
            "supportedTypes", List.of("PAPER", "PATENT", "PROJECT", "AWARD"),
            "licenseSummary", "CC BY 4.0",
            "isSimulated", false
        );
        sourcePaperOnly = d(
            "sourceId", "DS-PAPER",
            "name", "Paper Source",
            "supportedTypes", List.of("PAPER"),
            "licenseSummary", "CC0 1.0",
            "isSimulated", true
        );
        governance.ensureKeys();
    }

    @Test void liveMetadataPreservesEvidenceAndUsesStableInstitutions() {
        D author=d("id","https://openalex.org/A101","display_name","Wang Wei");
        D university=d("id","https://openalex.org/I701","display_name","Same Label");
        D input=d("id","https://openalex.org/W1234","display_name","Synthetic algorithm study","publication_year",2024,
            "authorships",List.of(d("author",author,"institutions",List.of(university,university,university.with("id","I702"))),
                d("author",author.with("orcid","0000-0002-1825-0097"),"is_corresponding",true)),
            "abstract_inverted_index",d("synthetic",List.of(0,2),"example",List.of(1)));
        D raw=LiveSources.openAlex(input,true);
        assertEquals("synthetic example synthetic",raw.s("abstractText"));
        assertFalse(LiveSources.openAlex(input).containsKey("abstractText"));
        assertEquals("A101",raw.rows("authors").get(0).s("openAlexId"));
        assertNull(raw.o("paper").get("citationCount"));
        assertEquals(0,LiveSources.openAlex(input.with("cited_by_count",0)).o("paper").get("citationCount"));
        D live=sourceAll.with("adapter","openalex","sourceId","DS-OPENALEX");
        Governance.Outcome saved=governance.process(raw,live,"raw/1",null,"","","",d());
        assertEquals("INSERTED",saved.action());
        var people=saved.record().rows("authors");
        assertNull(people.get(0).get("scholarId"));
        assertEquals("S-1",people.get(1).s("scholarId"));
        assertTrue(people.get(1).b("correspondingAuthor"));
        assertEquals(List.of("OA-I701","OA-I702"),saved.record().rows("institutions").stream().map(i->i.s("institutionId")).toList());
        assertEquals(2,store.localInstitutions().size());
        assertEquals("I701",store.require("institutions","OA-I701").s("openAlexId"));
        assertEquals("UNCHANGED",governance.process(raw,live,"raw/2",null,"","","",d()).action());
        store.save("institutions","I002",store.require("institutions","I002").with("openAlexId","I703"));
        D withLink=raw.with("institutions",List.of(d("openAlexId","I703","name","Alternative label")));
        var linked=governance.process(withLink,live,"raw/3",null,"","","",d()).record();
        assertEquals("I002",linked.rows("institutions").get(0).s("institutionId"));
        assertNull(store.find("institutions","OA-I703"));
        D file=raw.with("institutions",List.of(d("openAlexId","I704","name","Unconfirmed lab")),"isSimulated",true);
        var result=governance.process(file,sourceAll,"raw/4",null,"","","",d());
        assertTrue(result.record().rows("institutions").isEmpty());
        assertNull(store.find("institutions","OA-I704"));
    }

    @Test void rejectIncompleteAbstractsAndDoNotGuessTheDiscipline() {
        for(D invalid:List.of(d("a",List.of(1)),d("a",List.of(-1)),d("a",List.of(0),"b",List.of(0)),
            d("a",List.of(999999)),d("a","0"),d("a",List.of(0.0)),d("a".repeat(10001),List.of(0))))
            assertEquals("",LiveSources.abstractText(invalid));
        D unknown=LiveSources.dblp(d("info",d("title","Unmapped record")));
        assertEquals(List.of("F-OTHER"),unknown.ids("fields"));
        assertNull(unknown.o("paper").get("citationCount"));
    }

    @Test
    void normalizeAndCleanAllFourTypesWithWarningsAndEntities() {
        D rawPaper = d(
            "sourceIdentifier", "paper-1",
            "type", "paper",
            "title", "  <b>AI</b>   Research  ",
            "sourceUpdatedAt", "2026-10-20T08:00:00Z",
            "authors", List.of(
                d("name", "", "orcid", "0000-0002-1825-0097", "contributorRole", "AUTHOR", "correspondingAuthor", true),
                d("name", "Wang Wei")
            ),
            "institutions", List.of("I001", "EXU", "Unknown Lab"),
            "fields", List.of(),
            "paper", d(
                "doi", " https://doi.org/10.1234/ABC ",
                "publicationYear", "2024",
                "publicationDate", "2024-05",
                "citationCount", "-3",
                "keywords", List.of("AI")
            ),
            "source", d("recordUrl", "https://example.org/p/1")
        );
        Governance.Outcome out = governance.process(rawPaper, sourceAll, "raw/1", "admin", "", "", "", d());
        assertEquals("INSERTED", out.action());
        assertTrue(out.indexed());
        assertEquals("AI Research", out.record().s("title"));
        assertEquals("10.1234/abc", out.record().o("paper").s("doi"));
        assertNull(out.record().o("paper").get("citationCount"));
        assertEquals("MONTH", out.record().o("datePrecision").s("publicationDate"));
        assertEquals("F-OTHER", out.record().rows("fields").get(0).s("fieldId"));
        assertNotNull(out.issue());
        assertEquals("ENTITY_REVIEW", out.issue().s("issueType"));

        // Historical alias matched by year (2005 in 1990..2010) + invalid date & invalid DOI warnings
        D rawPaper2 = d(
            "sourceIdentifier", "paper-2",
            "type", "PAPER",
            "title", "Historical Affiliation Study",
            "updatedAt", "2026-10-21 10:00:00",
            "authors", List.of("New Author"),
            "institutions", List.of("Old Example College"),
            "fields", List.of("F0812"),
            "paper", d("doi", "not-a-doi", "publicationYear", 2005, "publicationDate", "2005-02-30", "citationCount", 7)
        );
        Governance.Outcome out2 = governance.process(rawPaper2, sourceAll, "raw/2", "admin", "", "", "", d());
        assertEquals("INSERTED", out2.action());
        assertNull(out2.issue());
        assertEquals(2005L, out2.record().n("year"));
        assertEquals("I001", out2.record().rows("institutions").get(0).s("institutionId"));
        assertNull(out2.record().o("paper").get("doi"));
        assertNull(out2.record().o("paper").get("publicationDate"));
        assertEquals(7L, out2.record().o("paper").n("citationCount"));

        // Patent, Project, Award strong keys and event years
        D patent = d(
            "sourceIdentifier", "pat-1",
            "type", "PATENT",
            "title", "Quantum Switch",
            "updatedAt", "2026-10-21",
            "authors", List.of(d("name", "Inventor A", "contributorRole", "INVENTOR")),
            "fields", List.of("F0812"),
            "patent", d("publicationNumber", "CN123456A", "applicationDate", "2022-01-01", "authorizationDate", "2023-06-01", "publicationDate", "2022-09-15")
        );
        Governance.Outcome patOut = governance.process(patent, sourceAll, "raw/pat", "admin", "", "", "", d());
        assertEquals("INSERTED", patOut.action());
        assertEquals(2022L, patOut.record().n("year"));

        D project = d(
            "sourceIdentifier", "prj-1",
            "type", "PROJECT",
            "title", "National Graph Project",
            "authors", List.of(d("name", "PI B", "contributorRole", "PROJECT_LEADER")),
            "fields", List.of("F0812"),
            "project", d("fundingSource", "NSFC", "projectNumber", "624001", "startDate", "2024-01-01", "endDate", "2026-12-31")
        );
        Governance.Outcome prjOut = governance.process(project, sourceAll, "raw/prj", "admin", "", "", "", d());
        assertEquals("INSERTED", prjOut.action());
        assertEquals(2024L, prjOut.record().n("year"));

        D award = d(
            "sourceIdentifier", "awd-1",
            "type", "AWARD",
            "title", "Best Systems Award",
            "authors", List.of(d("name", "Winner C", "contributorRole", "AWARD_RECIPIENT")),
            "fields", List.of("F0812"),
            "award", d("awardingBody", "ACM", "awardNumber", "AW-2025-1", "awardName", "Best Paper", "awardDate", "2025")
        );
        Governance.Outcome awdOut = governance.process(award, sourceAll, "raw/awd", "admin", "", "", "", d());
        assertEquals("INSERTED", awdOut.action());
        assertEquals(2025L, awdOut.record().n("year"));
        assertEquals("YEAR", awdOut.record().o("datePrecision").s("awardDate"));
    }

    @Test
    void validationQuarantinesInvalidInputs() {
        // Missing sourceIdentifier
        assertEquals("QUARANTINED", governance.process(d("type", "PAPER", "title", "T"), sourceAll, "r", "a", "", "", "", d()).action());
        // Invalid sourceUpdatedAt
        assertEquals("QUARANTINED", governance.process(d("sourceIdentifier", "x", "sourceUpdatedAt", "bad-date", "type", "PAPER", "title", "T"), sourceAll, "r", "a", "", "", "", d()).action());
        // Unsupported type for source
        assertEquals("QUARANTINED", governance.process(d("sourceIdentifier", "x", "type", "PATENT", "title", "T", "authors", List.of("A")), sourcePaperOnly, "r", "a", "", "", "", d()).action());
        // Blank title
        assertEquals("QUARANTINED", governance.process(d("sourceIdentifier", "x", "type", "PAPER", "title", "   ", "authors", List.of("A")), sourceAll, "r", "a", "", "", "", d()).action());
        // Reversed dates (endDate < startDate)
        assertEquals("QUARANTINED", governance.process(d(
            "sourceIdentifier", "x", "type", "PROJECT", "title", "Bad Dates", "authors", List.of("A"),
            "project", d("startDate", "2025-05-01", "endDate", "2024-05-01")
        ), sourceAll, "r", "a", "", "", "", d()).action());
        // Year out of range
        assertEquals("QUARANTINED", governance.process(d(
            "sourceIdentifier", "x", "type", "PAPER", "title", "Old", "year", 900, "authors", List.of("A"), "paper", d("publicationYear", 900)
        ), sourceAll, "r", "a", "", "", "", d()).action());
        // Conflicting scholarId and ORCID
        assertEquals("QUARANTINED", governance.process(d(
            "sourceIdentifier", "x", "type", "PAPER", "title", "Conflict", "year", 2024,
            "authors", List.of(d("scholarId", "S-1", "orcid", "0000-0001-5109-3700")), "paper", d("publicationYear", 2024)
        ), sourceAll, "r", "a", "", "", "", d()).action());
        // Empty authors
        assertEquals("QUARANTINED", governance.process(d(
            "sourceIdentifier", "x", "type", "PAPER", "title", "No Authors", "year", 2024, "authors", List.of(), "paper", d("publicationYear", 2024)
        ), sourceAll, "r", "a", "", "", "", d()).action());
    }

    @Test
    void deduplicationReplayStaleUpdateLinkSplitAndCorrect() {
        D base = d(
            "sourceIdentifier", "ext-100",
            "type", "PAPER",
            "title", "Distributed Knowledge Graph Indexing",
            "sourceUpdatedAt", "2026-05-01T10:00:00Z",
            "authors", List.of("Alice"),
            "fields", List.of("F0812"),
            "paper", d("doi", "10.5555/dkgi-100", "publicationYear", 2025, "citationCount", 5)
        );
        Governance.Outcome first = governance.process(base, sourceAll, "raw/100", "admin", "", "", "", d());
        assertEquals("INSERTED", first.action());
        String aid = first.record().s("achievementId");

        // Exact replay -> UNCHANGED
        Governance.Outcome replay = governance.process(base, sourceAll, "raw/100", "admin", "", "", "", d());
        assertEquals("UNCHANGED", replay.action());

        // Older timestamp -> STALE
        D older = base.with("sourceUpdatedAt", "2026-04-01T10:00:00Z", "paper", d("doi", "10.5555/dkgi-100", "publicationYear", 2025, "citationCount", 1));
        assertEquals("STALE", governance.process(older, sourceAll, "raw/100-old", "admin", "", "", "", d()).action());

        // Newer timestamp -> UPDATED
        D newer = base.with("sourceUpdatedAt", "2026-06-01T10:00:00Z", "paper", d("doi", "10.5555/dkgi-100", "publicationYear", 2025, "citationCount", 12));
        Governance.Outcome updated = governance.process(newer, sourceAll, "raw/100-new", "admin", "", "", "", d());
        assertEquals("UPDATED", updated.action());
        assertEquals(12L, updated.record().o("paper").n("citationCount"));

        // Second source with same DOI and similar title -> LINKED
        D fromAlt = d(
            "sourceIdentifier", "alt-100",
            "type", "PAPER",
            "title", "Distributed Knowledge Graph Indexing",
            "sourceUpdatedAt", "2026-06-02T10:00:00Z",
            "authors", List.of("Alice"),
            "fields", List.of("F0812"),
            "paper", d("doi", "10.5555/dkgi-100", "publicationYear", 2025, "citationCount", 15)
        );
        Governance.Outcome linked = governance.process(fromAlt, sourceSecond, "raw/alt-100", "admin", "", "", "", d());
        assertEquals("LINKED", linked.action());
        assertEquals(aid, linked.record().s("achievementId"));

        // Same DOI but completely different title -> STRONG_KEY_CONFLICT
        D badTitle = fromAlt.with("sourceIdentifier", "alt-conflict", "title", "Completely Unrelated Topic XYZ");
        Governance.Outcome conflict = governance.process(badTitle, sourceSecond, "raw/alt-bad", "admin", "", "", "", d());
        assertEquals("QUARANTINED", conflict.action());
        assertEquals("STRONG_KEY_CONFLICT", conflict.issue().s("issueType"));

        // Weak duplicate (no DOI, similar title, same year) -> DUPLICATE_REVIEW
        D weak = d(
            "sourceIdentifier", "alt-weak",
            "type", "PAPER",
            "title", "Distributed Knowledge Graph Indexings",
            "sourceUpdatedAt", "2026-06-03T10:00:00Z",
            "authors", List.of("Alice"),
            "fields", List.of("F0812"),
            "paper", d("publicationYear", 2025)
        );
        Governance.Outcome dupReview = governance.process(weak, sourceSecond, "raw/alt-weak", "admin", "", "", "", d());
        assertEquals("QUARANTINED", dupReview.action());
        assertEquals("DUPLICATE_REVIEW", dupReview.issue().s("issueType"));
        assertTrue(dupReview.issue().ids("candidateAchievementIds").contains(aid));

        // Manual LINK then SPLIT
        Governance.Outcome manualLink = governance.process(weak, sourceSecond, "raw/alt-weak", "admin", "LINK", aid, "", d());
        assertEquals("LINKED", manualLink.action());
        // Stale split target fails
        Governance.Outcome staleSplit = governance.process(weak, sourceSecond, "raw/alt-weak", "admin", "SPLIT", "", "A-wrong", d());
        assertEquals("STALE_DECISION", staleSplit.issue().s("issueType"));
        // Valid split creates a separate achievement
        Governance.Outcome split = governance.process(weak, sourceSecond, "raw/alt-weak", "admin", "SPLIT", "", aid, d());
        assertEquals("INSERTED", split.action());
        assertNotEquals(aid, split.record().s("achievementId"));

        // Manual KEEP_SEPARATE and CORRECT
        D weak2 = weak.with("sourceIdentifier", "alt-weak-2");
        Governance.Outcome separate = governance.process(weak2, sourceSecond, "raw/alt-weak-2", "admin", "KEEP_SEPARATE", "", "", d());
        assertEquals("INSERTED", separate.action());

        Governance.Outcome corrected = governance.process(
            weak2.with("title", "Corrected Graph Indexing Title"),
            sourceSecond, "raw/alt-weak-2", "admin", "CORRECT", "", "",
            d("title", "Corrected Graph Indexing Title")
        );
        assertEquals("UPDATED", corrected.action());
        assertEquals("Corrected Graph Indexing Title", corrected.record().s("title"));

        // Static helpers: simulated & sourceTime
        assertTrue(Governance.simulated(d("isSimulated", "true")));
        assertTrue(Governance.simulated(d("source", d("name", "课程模拟数据"))));
        assertTrue(Governance.sourceTime(d("sourceUpdatedAt", "2026-05-01T10:00:00+08:00")) > 0);
        assertEquals(0L, Governance.sourceTime(d()));
    }

    @Test
    void importFilesStagesJsonCsvXmlAndXlsxAndRejectsInvalidFiles() throws Exception {
        // 1. JSON array & wrapper object
        byte[] jsonArr = Json.bytes(List.of(d("sourceIdentifier", "j1", "type", "PAPER", "title", "JSON Paper")));
        ImportFiles.Staged sJson = ImportFiles.stage(new Wire.Part("file", "papers.json", "application/json", jsonArr), "imp/j1", sourceAll, objects);
        assertEquals(1, sJson.count());
        assertEquals(1, sJson.batches());
        assertEquals("json", sJson.format());

        byte[] jsonObj = Json.bytes(d("meta", "v1", "records", List.of(d("sourceIdentifier", "j2", "type", "PAPER", "title", "Wrapped"))));
        ImportFiles.Staged sJsonObj = ImportFiles.stage(new Wire.Part("file", "wrapped.json", "application/json", jsonObj), "imp/j2", sourceAll, objects);
        assertEquals(1, sJsonObj.count());

        // 2. CSV with BOM, quoted commas/quotes, nested columns, pipe & JSON array values, implicit type
        String csvText = "\ufeffsourceIdentifier,title,authors,paper.doi,paper.keywords\r\n"
            + "c1,\"Hello, \"\"World\"\"\",\"Alice | Bob\",10.1000/c1,\"[\"\"k1\"\",\"\"k2\"\"]\"\r\n"
            + "   ,   ,   ,   ,   \r\n";
        ImportFiles.Staged sCsv = ImportFiles.stage(new Wire.Part("file", "p.csv", "text/csv", csvText.getBytes(StandardCharsets.UTF_8)), "imp/c1", sourcePaperOnly, objects);
        assertEquals(1, sCsv.count());
        assertEquals("csv", sCsv.format());
        List<?> csvBatch = (List<?>) Json.parse(objects.get(ImportFiles.batchKey("imp/c1", 0)));
        D csvRow = obj(csvBatch.get(0));
        assertEquals("PAPER", csvRow.s("type"));
        assertEquals("Hello, \"World\"", csvRow.s("title"));
        assertEquals(List.of("Alice", "Bob"), csvRow.ids("authors"));

        // 3. XML records template & DBLP XML extract
        String xmlRecords = "<records><record><sourceIdentifier>x1</sourceIdentifier><type>PROJECT</type>"
            + "<title>XML <i>Project</i></title><authors><author>A1</author><author>A2</author></authors>"
            + "<fields>F0812 | F08</fields></record></records>";
        ImportFiles.Staged sXml = ImportFiles.stage(new Wire.Part("file", "proj.xml", "application/xml", xmlRecords.getBytes(StandardCharsets.UTF_8)), "imp/x1", sourceAll, objects);
        assertEquals(1, sXml.count());

        String dblpXml = "<dblp><article key=\"journals/test/2025\" mdate=\"2025-10-01\">"
            + "<author>Lin</author><author>Hu</author><title>DBLP Sample</title><year>2025</year><journal>JCS</journal></article></dblp>";
        ImportFiles.Staged sDblp = ImportFiles.stage(new Wire.Part("file", "dblp.xml", "application/xml", dblpXml.getBytes(StandardCharsets.UTF_8)), "imp/x2", sourceAll, objects);
        assertEquals(1, sDblp.count());

        // 4. XLSX workbook with sharedStrings + sheet1
        byte[] xlsxBytes = buildMinimalXlsx();
        ImportFiles.Staged sXlsx = ImportFiles.stage(new Wire.Part("file", "awards.xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", xlsxBytes), "imp/xlsx1", sourceAll, objects);
        assertEquals(1, sXlsx.count());
        assertEquals("xlsx", sXlsx.format());

        // 5. Error paths
        assertThrows(ApiError.class, () -> ImportFiles.stage(new Wire.Part("file", "bad.txt", "text/plain", "hi".getBytes()), "imp/e1", sourceAll, objects));
        assertThrows(ApiError.class, () -> ImportFiles.stage(new Wire.Part("file", "empty.json", "application/json", "[]".getBytes()), "imp/e2", sourceAll, objects));
        assertThrows(ApiError.class, () -> ImportFiles.stage(new Wire.Part("file", "bad.json", "application/json", "{\"x\":1}".getBytes()), "imp/e3", sourceAll, objects));
        assertThrows(ApiError.class, () -> ImportFiles.stage(new Wire.Part("file", "bad.csv", "text/csv", "sourceIdentifier,title\r\n1,\"unclosed".getBytes()), "imp/e4", sourcePaperOnly, objects));
        assertThrows(ApiError.class, () -> ImportFiles.stage(new Wire.Part("file", "badhdr.csv", "text/csv", "title,title\r\na,b".getBytes()), "imp/e5", sourceAll, objects));
        assertThrows(ApiError.class, () -> ImportFiles.stage(new Wire.Part("file", "badroot.xml", "application/xml", "<other/>".getBytes()), "imp/e6", sourceAll, objects));
    }

    private static byte[] buildMinimalXlsx() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(out)) {
            zos.putNextEntry(new ZipEntry("xl/sharedStrings.xml"));
            zos.write(("<sst><si><t>sourceIdentifier</t></si><si><t>type</t></si><si><t>title</t></si>"
                + "<si><t>aw-1</t></si><si><t>AWARD</t></si><si><t>Excel Award</t></si></sst>").getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();

            zos.putNextEntry(new ZipEntry("xl/worksheets/sheet1.xml"));
            zos.write(("<worksheet><sheetData>"
                + "<row><c r=\"A1\" t=\"s\"><v>0</v></c><c r=\"B1\" t=\"s\"><v>1</v></c><c r=\"C1\" t=\"s\"><v>2</v></c></row>"
                + "<row><c r=\"A2\" t=\"s\"><v>3</v></c><c r=\"B2\" t=\"s\"><v>4</v></c><c r=\"C2\" t=\"s\"><v>5</v></c></row>"
                + "</sheetData></worksheet>").getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        return out.toByteArray();
    }
}
