package asap;

import java.nio.file.*;
import java.util.*;
import static asap.Json.*;

/** Full catalog, including non-public formal records. Samples contain IDs for internal review only. */
public final class CatalogAudit {
    static String key(D row){
        String stable=Governance.strong(row);
        if(stable.isBlank()){
            String first=row.rows("authors").stream().findFirst().orElseGet(Json::d).s("name");
            stable=signature(List.of(Governance.compare(row.s("title")),Records.year(row),Governance.compare(first)));
        }
        return signature(List.of(row.s("type"),Governance.simulated(row),stable));
    }

    private static D inspect(Store store,D row){
        var problems=new ArrayList<String>();
        if(row.s("title").isBlank()||Records.year(row)<=0||!Records.TYPES.contains(row.s("type"))||
            row.o(lower(row.s("type"))).isEmpty())problems.add("INCOMPLETE_METADATA");
        if(row.rows("fields").stream().noneMatch(f->!f.s("fieldId").equals("F-OTHER")&&store.find("fields",f.s("fieldId"))!=null))
            problems.add("UNCLASSIFIED");
        if(row.rows("authors").isEmpty()||row.rows("authors").stream().anyMatch(a->a.s("name").isBlank()||
            a.s("scholarId").isBlank()||!Records.visible(store.find("scholars",Records.scholarId(a.s("scholarId"))))))
            problems.add("CHECK_ATTRIBUTION");
        if(row.rows("institutions").isEmpty()||row.rows("institutions").stream().anyMatch(i->
            store.find("institutions",i.s("institutionId"))==null))problems.add("CHECK_INSTITUTION");
        D source=row.o("source");
        if(source.s("name").isBlank()||https(source.s("recordUrl"))==null||source.s("collectedAt").isBlank())problems.add("CHECK_SOURCE");
        return row.select("achievementId","type","version","isSimulated").with("flags",problems);
    }

    static D run(Store store,int size,long seed){
        return store.readSnapshot(()->{
            var sample=new ArrayList<String>();
            var rng=new Random(seed);
            class Reservoir {
                long count,unique;
                void accept(String id){
                    long slot=count<size?count:rng.nextLong(count+1);
                    count++;
                    if(sample.size()<size)sample.add(id);
                    else if(slot<size)sample.set((int)slot,id);
                }
            }
            var stats=new Reservoir();
            if(store instanceof Store.Sql db)db.query(c->{
                try(var p=c.createStatement();var r=p.executeQuery("SELECT COUNT(DISTINCT quality_key) FROM asap_work")){
                    r.next();stats.unique=r.getLong(1);
                }
                try(var p=c.prepareStatement("SELECT work_id FROM asap_work ORDER BY work_id")){
                    p.setFetchSize(Integer.MIN_VALUE);
                    try(var r=p.executeQuery()){while(r.next())stats.accept(r.getString(1));}
                }
                return null;
            });
            else{
                var distinct=new HashSet<String>();
                for(D row:store.scan("achievements")){stats.accept(row.s("achievementId"));distinct.add(key(row));}
                stats.unique=distinct.size();
            }
            var review=sample.stream().map(id->inspect(store,store.require("achievements",id))).toList();
            long duplicates=stats.count-stats.unique;
            return d("scope","All formal records, simulated and real keys separated","count",stats.count,"unique",stats.unique,
                "duplicateCount",duplicates,"duplicatePerMille",stats.count==0?null:1000.0*duplicates/stats.count,
                "seed",seed,"sampleSize",review.size(),"flagged",review.stream().filter(r->!r.ids("flags").isEmpty()).count(),
                "manualVerificationRequired",true,"sample",review);
        });
    }
    public static void main(String[] args)throws Exception{
        if(args.length!=1)throw new IllegalArgumentException("Specify a new audit JSON output path");
        Settings s=Settings.env(Settings.Role.DATA_EXECUTOR);
        if(s.jdbc().isBlank()||s.migrate())throw new IllegalArgumentException("Set ASAP_DB_URL and ASAP_DB_MIGRATE=false after migration");
        D report=run(new Store.Sql(s,false),100,20261223);
        Files.write(Path.of(args[0]),bytes(report),StandardOpenOption.CREATE_NEW);
        System.out.println(stringify(report.select("count","unique","duplicatePerMille","sampleSize","flagged")));
    }
}
