package asap;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static asap.Json.*;
import static org.junit.jupiter.api.Assertions.*;

class ReviewedPublicationTest {
    @TempDir Path directory;
    private Store store;
    private Records records;

    @BeforeEach void setup(){
        store=new Store.Filesystem(directory);
        records=new Records(store,null);
    }

    private D paper(String author,String doi){
        return d("type","PAPER","title","Conference Report","year",2024,
            "authors",List.of(d("name",author)),"paper",d("doi",doi,"publicationYear",2024));
    }

    @Test void differentIdentifiersKeepBothAuthorsAndRejectDuplicateCorrections(){
        D a=records.publishReviewed(paper("Alice","10.1234/one"),null,"reviewer","").record();
        D b=records.publishReviewed(paper("Bob","10.1234/two"),null,"reviewer","").record();
        String first=a.s("achievementId"),second=b.s("achievementId");
        assertNotEquals(first,second);
        assertEquals(2,records.published().size());
        assertEquals("Alice",records.achievement(first).rows("authors").get(0).s("name"));
        assertEquals("Bob",records.achievement(second).rows("authors").get(0).s("name"));
        D duplicate=paper("Alice","https://doi.org/10.1234/TWO").with("title","Other title");
        assertEquals(40901,assertThrows(ApiError.class,()->records.publishReviewed(duplicate,first,"reviewer","")).code);
        assertEquals(1,records.achievement(first).n("version"));
        assertEquals(2,store.all("indexEvents").size());
    }

    @Test void changedCandidatesInvalidateAnEarlierReview(){
        D pending=paper("Bob","");
        String approval=records.reviewMatches(pending,null);
        D first=records.publishReviewed(paper("Alice",""),null,"reviewer","").record();
        assertThrows(ApiError.class,()->records.publishReviewed(pending,null,"reviewer",approval));
        String reviewed=records.reviewMatches(pending,null);
        assertFalse(reviewed.isBlank());
        records.publishReviewed(d("abstractText","Revised"),first.s("achievementId"),"reviewer","");
        assertThrows(ApiError.class,()->records.publishReviewed(pending,null,"reviewer",reviewed));
        assertEquals(1,records.published().size());
    }

    @Test void changingOnlyTheSourceLinkKeepsTheImportProvenance(){
        D source=d("name","Primary archive","collectedAt","2025-01-02 09:00:00","recordUrl","https://example.test/old");
        D original=records.publishGoverned(paper("Alice","10.1234/source").with("source",source),null,"import").record();
        String id=original.s("achievementId");
        D patch=d("source",d("recordUrl",null));
        D updated=records.publishReviewed(patch,id,"reviewer","").record();
        assertEquals(source.with("recordUrl",null),updated.o("source"));
        records.protectReview(id,patch);
        D next=Records.mergePatch(original.with("source",source.with("collectedAt","2026-02-03 10:00:00")),
            records.achievement(id).o("_overrides"));
        assertEquals("2026-02-03 10:00:00",next.o("source").s("collectedAt"));
        assertNull(next.o("source").get("recordUrl"));
    }

    @Test void legacyCorrectionsAreSearchableByTitleAndScholarWithoutChangingTheirPatch(){
        D original=records.publishReviewed(paper("Alice","10.1234/search"),null,"reviewer","").record();
        store.save("scholars","S1",d("scholarId","S1","name","Alice Chen"));
        D change=d("applicationId","C1","accountId","owner","achievementId",original.s("achievementId"),
            "scholarId","S1","changeType","CORRECTION","status","PENDING_REVIEW","changeContent",d("paper",d("citationCount",9)));
        store.save("changes","C1",change);
        var changes=new Changes(store,records,null,null);
        for(String query:List.of("conference","Alice Chen","C1")){
            var call=new Wire.Call(null,"listAdminChangeApplications","test",d(),d("q",query),d(),Map.of(),
                new Auth.Actor("reviewer","ADMIN","","",d()));
            var result=obj(changes.run(call).value());
            assertEquals(1,result.n("total"),query);
            assertEquals(original.s("title"),result.rows("list").get(0).s("title"));
        }
        assertEquals(change.o("changeContent"),store.require("changes","C1").o("changeContent"));
    }

    @Test void explicitNullCannotEraseOneCopyOfAKnownYear(){
        D first=records.publishReviewed(paper("Alice","10.1234/year"),null,"reviewer","").record();
        String id=first.s("achievementId");
        D clear=d("paper",d("publicationYear",null));
        assertEquals(40002,assertThrows(ApiError.class,()->records.publishReviewed(clear,id,"reviewer","")).code);
        assertEquals(2024,records.achievement(id).o("paper").n("publicationYear"));
        assertEquals(1,records.achievement(id).n("version"));
        D revised=records.publishReviewed(clear.with("year",2026),id,"reviewer","").record();
        assertEquals(2026,revised.o("paper").n("publicationYear"));
        assertEquals(2026,revised.n("year"));
    }

    @Test void correctingOneYearCanReleaseAnUnboundSample(){
        Governance governance=new Governance(store,records);
        governance.ensureKeys();
        D source=d("sourceId","synthetic","supportedTypes",List.of("PAPER"));
        D sample=paper("Alice","10.1234/sample").with("sourceIdentifier","sample-1");
        D patch=d("paper",d("publicationYear",2025));
        var outcome=governance.process(Records.mergePatch(sample,patch),source,"fixture","reviewer","CORRECT","","",patch);
        assertEquals("INSERTED",outcome.action());
        assertEquals(2025,outcome.record().n("year"));
        assertEquals(2025,outcome.record().o("paper").n("publicationYear"));
    }

    @Test void eitherYearUpdatesSearchAndSurvivesFutureImports(){
        D original=records.publishGoverned(paper("Alice","10.1234/one"),null,"import").record();
        String id=original.s("achievementId");
        D patch=d("paper",d("publicationYear",2025));
        D updated=records.publishReviewed(patch,id,"reviewer","").record();
        assertEquals(2025,updated.n("year"));
        assertEquals("10.1234/one",updated.o("paper").s("doi"));
        assertEquals(1,Discovery.filtered(List.of(updated),d("yearFrom",2025),Set.of(),true).size());
        records.protectReview(id,patch);
        D restored=Records.mergePatch(original,records.achievement(id).o("_overrides"));
        assertEquals(2025,restored.n("year"));
        assertEquals(2025,restored.o("paper").n("publicationYear"));
        D next=records.publishReviewed(d("year",2026),id,"reviewer","").record();
        assertEquals(2026,next.o("paper").n("publicationYear"));
        assertThrows(ApiError.class,()->records.publishReviewed(paper("Alice","").with("year",2023),id,"reviewer",""));
        assertEquals(2026,records.achievement(id).n("year"));
    }
}
