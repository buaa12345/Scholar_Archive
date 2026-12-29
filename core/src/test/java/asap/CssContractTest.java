package asap;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static asap.Json.*;
import static org.junit.jupiter.api.Assertions.*;

/** Exercise the CSS wire protocol using synthetic responses on a random loopback port. */
class CssContractTest {
    @TempDir Path root;
    record Reply(int status,D body){}
    record Call(String method,String path,byte[] bytes){D body(){return Json.read(bytes);}}
    final Queue<Reply> replies=new ConcurrentLinkedQueue<>();
    final Queue<Call> requests=new ConcurrentLinkedQueue<>();
    HttpServer server;
    Index.Css css;
    Settings settings;
    D paper;
    void reply(int status,D body){replies.add(new Reply(status,body));}

    @BeforeEach void start() throws Exception {
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/",exchange->{
            try(exchange){
                requests.add(new Call(exchange.getRequestMethod(),exchange.getRequestURI().toString(),
                    exchange.getRequestBody().readAllBytes()));
                Reply next=replies.remove();
                byte[] data=bytes(next.body);
                boolean head=exchange.getRequestMethod().equals("HEAD");
                exchange.sendResponseHeaders(next.status,head?-1:data.length);
                if(!head)exchange.getResponseBody().write(data);
            }
        });
        server.start();
        String url="http://127.0.0.1:"+server.getAddress().getPort();
        settings=new Settings(Settings.Role.SEARCH,root,root,root,false,false,false,"127.0.0.1",0,
            "","","",url,"asap-test","","","file","","","","","","",false,"",url,false);
        css=new Index.Css(settings);
        paper=OfflineCatalog.row(0).with("achievementId","A1","version",7,
            "fields",List.of(d("fieldId","F0701")),"institutions",List.of(d("institutionId","I001")));
    }
    @AfterEach void close(){server.stop(0);}

    @Test void initializeAndPublish() {
        reply(404,d());reply(200,d());css.initialize();
        assertEquals("HEAD",requests.remove().method);
        assertEquals("keyword",requests.remove().body().o("mappings").o("properties").o("authorIds").s("type"));
        reply(200,d());css.initialize();assertEquals("HEAD",requests.remove().method);
        reply(201,d());css.upsert(paper);
        var put=requests.remove();
        assertTrue(put.path.contains("version_type=external_gte&version=7"));
        assertEquals(List.of("F0701"),put.body().ids("fieldIds"));
        assertFalse(put.body().containsKey("_dedup"));
        reply(409,d());css.withdraw("A1",6);
        assertTrue(requests.remove().body().b("isWithdrawn"));
        assertThrows(ApiError.class,()->css.withdraw("bad/id",1));
        reply(503,d());assertThrows(ApiError.class,()->css.upsert(paper));
    }

    @Test void partialBulkAndVersionReconciliation() {
        reply(200,d("items",List.of(d("index",d("_id","A1","status",201)),
            d("index",d("_id","A2","status",429)),d("index",d("_id","A3","status",409)))));
        assertEquals(Set.of("A1","A3"),css.apply(List.of(new Index.Mutation("A1",7,paper),
            new Index.Mutation("A2",5,null),new Index.Mutation("A3",2,null))));
        var bulk=requests.remove();
        assertTrue(bulk.path.contains("_bulk"));
        assertEquals(6,new String(bulk.bytes,java.nio.charset.StandardCharsets.UTF_8).lines().count());
        var doc=d("_id","A1","_version",7,"found",true,"_source",d("isWithdrawn",true));
        reply(200,d("docs",List.of(doc,d("_id","A2","found",false))));
        var expected=new Index.Projection("A1",7,true);
        assertEquals(Map.of("A1",expected),css.versions(List.of("A1","A2")));
        assertEquals(List.of("A1","A2"),requests.remove().body().ids("ids"));
        reply(200,d("hits",d("hits",List.of(doc))));
        assertEquals(List.of(expected),css.after("A0",1));
        assertEquals(List.of("A0"),requests.remove().body().ids("search_after"));
        reply(200,d("docs",List.of(d("error","unavailable"))));
        assertThrows(ApiError.class,()->css.versions(List.of("A1")));
    }

    @Test void combinedSearchHonorsVisibilityAndStrictPageLimit() {
        Store store=Store.open(settings);
        store.save("fields","F0701",d("name","Mathematics"));
        store.save("scholars","S1",d("name","Public"));
        store.save("scholars","S2",d("name","Private","visibility","PRIVATE"));
        var logic=new Discovery(store,new Records(store,settings),css);
        var hits=d("hits",List.of(d("_source",Index.Css.publicDoc(paper))),"total",d("value",1));
        reply(200,d("hits",hits,"aggregations",d(
            "authors",d("buckets",List.of(d("key","S1","doc_count",1),d("key","S2","doc_count",1))),
            "fields",d("buckets",List.of(d("key","F0701","doc_count",1))))));
        D query=d("q","study","authorName","Synthetic","types",List.of("PAPER"),"yearFrom",2016,
            "yearTo",2025,"fieldIds",List.of("F0701"),"dataScope","SIMULATED");
        D page=css.search(query,logic);
        assertEquals(1,page.n("total"));
        assertFalse(page.rows("list").get(0).containsKey("authorIds"));
        assertEquals("Mathematics",page.o("facets").rows("fields").get(0).s("label"));
        assertEquals(List.of("Public","S2"),page.o("facets").rows("authors").stream().map(x->x.s("label")).toList());
        D body=requests.remove().body();
        assertTrue(body.b("track_total_hits"));
        assertTrue(body.ids("_source").contains("authors"));
        assertFalse(body.ids("_source").contains("abstractText"));
        assertTrue(body.o("query").containsKey("function_score"));
        assertThrows(ApiError.class,()->css.search(d("page",501,"pageSize",20),logic));
        reply(200,d("hits",hits));
        assertNull(css.search(d("includeFacets",false,"sort","year_desc"),logic).get("facets"));
        assertFalse(requests.remove().body().containsKey("aggs"));
        reply(200,d("hits",d("hits",List.of(d("_id","A2")))));
        assertEquals(List.of("A2"),css.relatedCandidates(paper));
        assertTrue(requests.remove().body().o("query").o("bool").rows("must_not").size()>=2);
        reply(200,d("timed_out",true));
        assertThrows(ApiError.class,css::summary);
    }

    @Test void suggestionsSkipFacetsCountsAndUnneededFields(){
        reply(200,d("hits",d("hits",List.of(d("_source",Index.Css.publicDoc(paper))))));
        assertEquals("A1",css.suggestions("Synthetic").get(0).s("achievementId"));
        D body=requests.remove().body();
        assertEquals(List.of("achievementId","title","authors"),body.ids("_source"));
        assertEquals(false,body.get("track_total_hits"));
        assertFalse(body.containsKey("aggs"));
        reply(200,d("timed_out",true));
        assertThrows(ApiError.class,()->css.suggestions("Synthetic"));
    }

    @Test void relatedRechecksTheCatalogAndPrivateContributors(){
        Store store=Store.open(settings);
        var logic=new Discovery(store,new Records(store,settings),css);
        D origin=paper.with("authors",List.of(d("name","Author","scholarId","S1")));
        store.save("achievements","A1",origin);
        store.save("achievements","A2",origin.with("achievementId","A2"));
        store.save("achievements","A3",origin.with("achievementId","A3","visibility","PRIVATE"));
        store.save("scholars","S1",d("visibility","PRIVATE"));
        var call=new Wire.Call(null,"listRelatedAchievements","test",d("achievementId","A1"),d(),d(),Map.of(),null);
        reply(200,d("hits",d("hits",List.of(d("_id","A3"),d("_id","A2"),d("_id","missing"),d("_id","A2")))));
        D page=(D)logic.run(call).value();
        assertEquals(List.of("A2"),page.rows("items").stream().map(r->r.s("achievementId")).toList());
        assertFalse(page.rows("explanations").get(0).ids("reasons").contains("SHARED_CONTRIBUTORS"));
        reply(200,d("_shards",d("failed",1)));
        assertThrows(ApiError.class,()->logic.run(call));
    }
}
