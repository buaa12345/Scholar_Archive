package asap;

import java.nio.file.*;
import java.util.*;
import static asap.Json.*;

/** Deterministic checkpoint, restart and index repair check with no external services. */
public final class HarvestBatchCheck {
    private static final String TASK="T-checkpoint-fixture";
    private static final String SOURCE="DS-checkpoint-fixture";
    private static final String IMPORT="IM-checkpoint-fixture";
    private static final String KEY="imports/"+IMPORT;

    private static void require(boolean value,String reason){if(!value)throw new AssertionError(reason);}
    private static D current(Store store){return store.require("tasks",TASK);}
    private static void command(Harvest harvest,String command){
        D state=current(harvest.store);
        Wire.Request request=new Wire.Request("POST","/api/v1/admin/crawl-tasks/"+TASK+"/"+command,null,Map.of(),new byte[0],"127.0.0.1");
        String operation=command.equals("stop")?"stopCrawlTask":command.equals("retry")?"retryCrawlTask":"startCrawlTask";
        var actor=new Auth.Actor("test-admin","ADMIN","","",d());
        require(harvest.run(new Wire.Call(request,operation,"fixture",d("taskId",TASK),d(),
            d("expectedVersion",state.n("version")),Map.of(),actor)).status()==202,"Task action was rejected");
    }

    public static void main(String[] args)throws Exception{
        Path scratch=Files.createTempDirectory(Path.of(args[0]),"harvest-batch-");
        Settings settings=Settings.env(Settings.Role.DATA_EXECUTOR);
        Store store=new Store.Filesystem(scratch.resolve("db"));
        var backing=new ObjectsStore.Local(scratch.resolve("objects"));
        boolean[] fail={false};
        ObjectsStore objects=new ObjectsStore(){
            @Override public void put(String key,byte[] data,String media){backing.put(key,data,media);}
            @Override public byte[] get(String key){
                if(fail[0]&&key.startsWith("raw/"+TASK+"/1/"))throw ApiError.unavailable();
                return backing.get(key);
            }
        };
        var auth=new Auth(store,settings,Auth.PORTABLE);
        var catalog=new Records(store,settings);
        var index=new Index.Local(store);
        var changes=new Changes(store,catalog,new Evidence(store,catalog,objects,auth,settings,null),auth);
        var harvest=new Harvest(store,objects,auth,settings);
        var worker=new HarvestWorker(harvest,catalog,index,changes);
        var records=new ArrayList<D>();
        for(int i=0;i<2000;i++){
            if(i!=0&&i!=1000){
                records.add(d("type","AWARD","sourceIdentifier","excluded-"+i));
                continue;
            }
            records.add(d("type","PAPER","sourceIdentifier","checkpoint-"+i,"updatedAt","2026-11-28T09:00:00Z","year",2025,
                "title",i==0?"Checkpoint fixture 0":"Unclassified survey 1000","isSimulated",true,"authors",List.of("Fixture Contributor"),"fields",List.of(i==0?"F0701":"UNKNOWN"),"institutions",List.of("BUAA"),
                "paper",d("doi","10.4242/checkpoint-"+i,"publicationYear",2025)));
        }
        D source=d("sourceId",SOURCE,"name","Checkpoint fixture","enabled",true,"whitelistStatus","APPROVED",
            "supportedTypes",List.of("PAPER","AWARD"),"licenseSummary","Synthetic test data","adapter","template");
        var staged=ImportFiles.stage(new Wire.Part("file","test.json","application/json",Json.bytes(records)),KEY,source,objects);
        require(staged.count()==2000&&staged.batches()==2,"Expected two 1,000-row batches");
        store.save("sources",SOURCE,source);
        catalog.initializeClassification();
        store.save("imports",IMPORT,d("objectKey",KEY,"batchCount",staged.batches()));
        harvest.save(d("taskId",TASK,"version",1,"status","PENDING","phase","WAITING","requested",true,"sourceId",SOURCE,
            "scopeKey","fixture-scope","importMaterialId",IMPORT,"createdAt",time(),"mode","FULL","scope",d("types",List.of("PAPER"))));
        require(worker.crawl()&&current(store).n("fetchBatches")==1,"First raw page was not committed");
        command(harvest,"stop");
        worker.crawl();
        require(current(store).s("status").equals("STOPPED")&&current(store).n("fetchBatches")==1,"Raw checkpoint did not survive stop");
        command(harvest,"start");
        worker=new HarvestWorker(harvest,catalog,index,changes);
        worker.crawl();
        require(current(store).n("fetchBatches")==2&&current(store).n("fetchedCount")==2000,"Fetch did not resume at the second batch");
        worker.data();
        require(current(store).n("governBatch")==1&&current(store).n("processedCount")==1000,"First governance transaction did not commit");
        fail[0]=true;worker.data();
        require(current(store).s("status").equals("FAILED")&&current(store).n("processedCount")==1000,"Failure advanced the governance cursor");
        require(store.find("watermarks","fixture-scope")==null,"Watermark advanced before index confirmation");
        fail[0]=false;command(harvest,"retry");
        worker=new HarvestWorker(harvest,catalog,index,changes);
        for(int i=0;i<12&&!Harvest.TERMINAL.contains(current(store).s("status"));i++)worker.data();
        D done=current(store);
        require(done.s("status").equals("SUCCEEDED")&&done.n("processedCount")==2000&&done.n("insertedCount")==2&&
            done.n("filteredCount")==1998&&done.n("indexedCount")==2,"Retry replayed or skipped committed work.");
        require(store.find("watermarks","fixture-scope").n("sourceWatermark")>0,"Index-confirmed watermark is missing");

        D report=harvest.report(done,d());
        require(report.o("qualitySummary").n("unclassifiedCount")==1,"Wrong unclassified count after retry");
        require(store.all("governance").size()==1&&store.all("governance").get(0).rows("warnings").get(0).s("code").equals("UNCLASSIFIED"),
            "Unexpected entity review for a valid discipline or institution alias");
        D math=catalog.published().stream().filter(r->r.s("title").endsWith(" 0")).findFirst().orElseThrow();
        require(math.rows("fields").get(0).s("fieldId").equals("F0701")&&math.rows("institutions").get(0).s("institutionId").equals("I-BUAA"),
            "Math field or institution did not survive governance");
        D first=catalog.published().get(0);
        String id=first.s("achievementId");
        store.delete("searchIndex",id);
        index.upsert(d("achievementId","A-orphan-fixture","version",1,"title","Orphan fixture","type","PAPER"));
        store.tx(()->IndexReconciliation.start(store,"test-admin"));
        for(int i=0;i<20&&!Set.of("SUCCEEDED","FAILED").contains(IndexReconciliation.status(store).s("status"));i++)worker.data();
        D result=IndexReconciliation.status(store);
        require(result.s("status").equals("SUCCEEDED")&&result.n("completedRepairs")==2,"Missing or orphaned projections did not reconcile");
        var versions=index.versions(List.of(id,"A-orphan-fixture"));
        require(versions.get(id).version()==first.n("version")&&!versions.get(id).withdrawn()&&versions.get("A-orphan-fixture").withdrawn(),
            "Search projection did not contain the repaired version and withdrawal");
        System.out.println("PASS two durable 1,000-row batches, stop/resume, fetch failure/retry, watermark and missing/orphan index repair");
    }
}
