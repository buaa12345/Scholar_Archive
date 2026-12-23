package asap;

import java.nio.file.*;
import java.util.*;
import static asap.Json.*;

/** Deterministic synthetic inputs only. The MySQL harness provisions an isolated loopback database. */
public final class OfflineCatalog {
    private static final String TASK="T-offline",SOURCE="DS-offline",KEY="imports/offline";
    private static final List<String> FIELDS=List.of("F0701","F0702","F0710","F0809","F0810","F0811","F0812","F0830","F1001","F0202");
    private static final List<String> UNIVERSITIES=List.of("I-BUAA","I-THU","I-USTC","I-ZJU","I-PKU","I-SJTU","I-CAS");
    private static String scholar(int n){return "S-00000000-0000-4000-8000-"+(100000000000L+n);}
    private static D author(int n){return d("scholarId",scholar(n),"name","Synthetic Contributor "+n);}
    static D row(int i){
        String type=Records.TYPE_ORDER.get(i%4),number="SIM-"+i,hash=sha(number).substring(0,10);
        int year=2016+(i/4)%10,person=i%100;
        String date=year+"-04-12";
        D detail=switch(type){
            case "PAPER"->d("doi","10.99999/synthetic."+i,"journalOrConference","Synthetic Proceedings","publicationDate",date,
                "publicationYear",year,"citationCount",i%127,"keywords",List.of("Synthetic study","Topic "+(i%23)));
            case "PATENT"->d("patentNumber",number,"jurisdiction","CN","applicationDate",date,"status","Published");
            case "PROJECT"->d("projectNumber",number,"fundingSource","Demo Foundation","startDate",date,"endDate",(year+1)+"-04-12");
            case "AWARD"->d("awardNumber",number,"awardName","Synthetic Research Award","awardingBody","Demo Council","awardDate",date);
            default->throw new IllegalStateException();
        };
        return d("type",type,"title",hash+" Synthetic "+lower(type)+" "+number,"year",year,"sourceIdentifier",number,
            "sourceUpdatedAt",date,"isSimulated",true,"fields",List.of(FIELDS.get(person%FIELDS.size())),
            "institutions",List.of(UNIVERSITIES.get(person%UNIVERSITIES.size())),"authors",List.of(author(person),author((person+1+i/100%97)%100)),
            "source",d("name","Offline synthetic catalog","recordUrl","https://example.invalid/records/"+number),lower(type),detail);
    }
    static D build(Path root,int count,String mode)throws Exception{
        boolean mysql=mode.equals("mysql"),shardsOnly=mode.equals("shards");
        String url=mysql?Settings.get("ASAP_DB_URL",""):"";
        if(mysql&&!url.matches("jdbc:mysql://127[.]0[.]0[.]1:[0-9]+/asap_test[?].+"))
            throw new IllegalArgumentException("Use the disposable scripts/test-mysql.ps1 instance");
        Files.createDirectory(root);
        Settings settings=new Settings(Settings.Role.DATA_EXECUTOR,root,root,Path.of("contract/openapi.json"),false,false,false,
            "127.0.0.1",0,url,mysql?Settings.get("ASAP_DB_USER",""):"",mysql?Settings.get("ASAP_DB_PASSWORD",""):"",
            "","","","","file","","","","","","",true,TASK,"http://127.0.0.1",false);
        var objects=new ObjectsStore.Local(root.resolve("objects"));
        Store store=shardsOnly?null:Store.open(settings);
        if(mysql)for(String bucket:List.of("tasks","accounts","scholars","achievements","indexEvents","searchIndex"))
            if(!store.after(bucket,"",1).isEmpty())throw new IllegalStateException("Expected an empty test catalog");
        int batches=0;
        for(int start=0;start<count;start+=1000){
            var rows=new ArrayList<D>();
            for(int i=start;i<Math.min(count,start+1000);i++)rows.add(row(i));
            if(shardsOnly)Files.write(root.resolve("batch-"+batches+".json"),bytes(rows),StandardOpenOption.CREATE_NEW);
            else objects.put(ImportFiles.batchKey(KEY,batches),bytes(rows),"application/json");
            batches++;
        }
        if(shardsOnly)return d("generated",count,"batches",batches);
        var catalog=new Records(store,settings);
        var harvest=new Harvest(store,objects,new Auth(store,settings,Auth.PORTABLE),settings);
        var worker=new HarvestWorker(harvest,catalog,new Index.Local(store),null);
        int pages=batches;
        java.util.function.Supplier<D> load=()->{
            catalog.initializeClassification();
            store.tx(()->{
                for(int i=0;i<100;i++)store.save("scholars",scholar(i),author(i).with("isPublic",true,"orcidPublic",false,
                    "fieldIds",List.of(FIELDS.get(i%FIELDS.size())),"institutionIds",List.of(UNIVERSITIES.get(i%UNIVERSITIES.size()))));
                store.save("sources",SOURCE,d("sourceId",SOURCE,"name","Offline synthetic catalog","enabled",true,"whitelistStatus","APPROVED",
                    "supportedTypes",Records.TYPE_ORDER,"licenseSummary","Synthetic fixture only","adapter","template","isSimulated",true));
                store.save("imports","offline",d("objectKey",KEY,"batchCount",pages));
                harvest.save(d("taskId",TASK,"version",1,"status","PENDING","phase","WAITING","requested",true,"sourceId",SOURCE,
                    "scopeKey",TASK,"importMaterialId","offline","createdAt",time(),"mode","FULL","scope",d("types",Records.TYPE_ORDER)));
                return null;
            });
            for(int n=0;n<pages;n++)worker.crawl();
            for(int n=0;n<pages*2+2&&!worker.done();n++){
                if(!worker.data())throw new IllegalStateException("Offline task stopped before completing");
                // Drain this page before governing another. Keep the pending queue bounded.
                for(int k=0;k<10&&worker.indexOne();k++){}
                if(mysql&&n<pages)System.out.println("Governed batch "+(n+1)+" / "+pages);
            }
            D done=store.require("tasks",TASK);
            if(!done.s("status").equals("SUCCEEDED")||done.n("insertedCount")!=count||done.n("indexedCount")!=count||
                done.n("reviewCount")!=0)throw new IllegalStateException("Incomplete governance or indexing "+stringify(done));
            var analytics=new Discovery(store,catalog,new Index.Local(store)).analytics;
            analytics.warm();
            D overview=analytics.report("getStatsDashboard",d());
            D audit=CatalogAudit.run(store,100,20261223);
            if(overview.n("achievementCount")!=count||audit.n("duplicateCount")!=0||audit.n("flagged")!=0)
                throw new IllegalStateException("Catalog audit or dashboard mismatch");
            return audit.with("byType",overview.get("byType"),"indexedCount",done.n("indexedCount"),"job",harvest.report(done,d()));
        };
        // MySQL commits each checkpoint. The small file demo writes one atomic snapshot.
        D result=mysql?load.get():store.tx(load);
        Files.write(root.resolve("audit.json"),bytes(result),StandardOpenOption.CREATE_NEW);
        return result.select("count","byType","indexedCount","duplicatePerMille","sampleSize","flagged");
    }
    public static void main(String[] args)throws Exception{
        if(args.length!=3||!Set.of("demo","shards","mysql").contains(args[0]))throw new IllegalArgumentException("demo|shards|mysql NEW_DIR ROW_COUNT");
        int count=Integer.parseInt(args[2]);
        if(count<1||count>(args[0].equals("demo")?20000:10000000))
            throw new IllegalArgumentException("Use shards or disposable MySQL for large runs");
        System.out.println(stringify(build(Path.of(args[1]),count,args[0])));
    }
}
