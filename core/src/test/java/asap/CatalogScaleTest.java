package asap;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.*;
import static asap.Json.*;
import static org.junit.jupiter.api.Assertions.*;

class CatalogScaleTest {
    @TempDir Path root;

    @Test void cssRequiresAllShardsAndCompleteBuckets(){
        D year=d("key",2025,"doc_count",3,"citations",d("value",14.0));
        D paper=d("key","PAPER","years",d("buckets",List.of(year,year.with("key",0,"doc_count",1,"citations",d("value",0)))));
        D reply=d("hits",d("total",d("value",4,"relation","eq")),"aggregations",d("types",d("buckets",List.of(paper))));
        var totals=Index.Css.parseSummary(reply);
        assertEquals(4,totals.count);
        assertEquals(14,totals.citations);
        assertEquals(1,totals.undated);
        assertEquals(3L,totals.years.get(2025L));
        assertThrows(ApiError.class,()->Index.Css.parseSummary(reply.with("timed_out",true)));
        assertThrows(ApiError.class,()->Index.Css.parseSummary(reply.with("_shards",d("failed",1))));
        assertThrows(ApiError.class,()->Index.Css.parseSummary(reply.with("hits",d("total",d("value",5,"relation","eq")))));
    }
    @Test void cursorCrossesPagesAndSamplingIsBounded(){
        Store store=new Store.Filesystem(root);
        D first=OfflineCatalog.row(0);
        store.tx(()->{
            for(int i=0;i<510;i++)store.save("achievements","a"+i,OfflineCatalog.row(i).with("achievementId","a"+i));
            store.save("achievements","duplicate",first.with("achievementId","duplicate","paper",d("doi","https://doi.org/10.99999/SYNTHETIC.0")));
            store.save("achievements","real",first.with("isSimulated",false,"achievementId","real"));
            return null;
        });
        D report=CatalogAudit.run(store,100,42);
        assertEquals(512,report.n("count"));
        assertEquals(511,report.n("unique"));
        assertEquals(1000.0/512,report.get("duplicatePerMille"));
        assertEquals(100,report.n("sampleSize"));
        assertEquals(100,report.n("flagged"));
        assertEquals(report,CatalogAudit.run(store,100,42));
    }
    @Test void newCatalogCoversAllMappedFieldsAndPreservesCustomLabels(){
        Store store=new Store.Filesystem(root);
        store.save("fields","F0701",d("fieldId","F0701","name","Custom mathematics","parentId","F07"));
        ReferenceData.install(store);
        assertEquals("Custom mathematics",store.require("fields","F0701").s("name"));
        var fields=LiveSources.mapFields("algorithm climate wireless robotics electronic mathematics physics genomics clinical economics",
            List.of(),List.of());
        assertEquals(10,fields.size());
        for(String code:fields)assertEquals(code.substring(0,3),store.require("fields",code).s("parentId"));
        var mapped=LiveSources.openAlex(d("display_name","Algebra","authorships",List.of(d("institutions",List.of(d("display_name","Beihang University"))))));
        assertEquals(List.of("Beihang University"),mapped.ids("institutions"));
        assertEquals(List.of("F0701"),mapped.ids("fields"));
    }
    @Test void offlinePipelinePublishesAndIndexesEachType() throws Exception {
        D report=OfflineCatalog.build(root.resolve("demo"),104,"demo");
        assertEquals(104,report.n("indexedCount"));
        assertEquals(100,report.n("sampleSize"));
        assertEquals(0,report.n("flagged"));
        assertEquals(4,report.rows("byType").size());
        assertTrue(report.rows("byType").stream().allMatch(r->r.n("count")==26));
    }
}
