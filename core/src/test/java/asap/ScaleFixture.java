package asap;

import java.io.*;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.function.Supplier;
import static asap.Json.*;

/**
 * Read-only benchmark fixture builder. Never use for uploads or live catalogs.
 * Every synthetic source key is unique by construction. Run the actual governance
 * and publication rules in bounded partitions before exporting each read model.
 */
public final class ScaleFixture {
    private static final int PEOPLE=10000;
    private static final D SOURCE=d("sourceId","SCALE","name","Scale fixture","isSimulated",true,
        "supportedTypes",Records.TYPE_ORDER,"licenseSummary","Synthetic benchmark");
    private static String idFor(int person){return "S-00000000-0000-4000-8000-"+(100000000000L+person);}
    private static D person(int n){return d("scholarId",idFor(n),"name","Synthetic Contributor "+n);}
    private static final class Partition implements Store {
        final Map<String,Map<String,D>> buckets=new HashMap<>();
        String taxonomy;
        public <T>T tx(Supplier<T> fn){return fn.get();}
        public <T>T readSnapshot(Supplier<T> fn){return fn.get();}
        public D find(String bucket,String key){return buckets.getOrDefault(bucket,Map.of()).get(key);}
        public List<D> all(String bucket){return List.copyOf(buckets.getOrDefault(bucket,Map.of()).values());}
        public List<Entry> after(String b,String key,int size){throw new UnsupportedOperationException();}
        public void delete(String b,String key){throw new UnsupportedOperationException();}
        public void save(String b,String key,D value){buckets.computeIfAbsent(b,k->new HashMap<>()).put(key,value);}
        public String taxonomy(){return taxonomy;}
    }
    private static void add(PreparedStatement p,Object... args)throws SQLException{
        int i=1;
        for(Object value:args)p.setObject(i++,value);
        p.addBatch();
    }
    public static void main(String[] args)throws Exception{
        int count=Integer.parseInt(args[0]);
        Path export=Path.of(args[1]);
        Settings settings=Settings.env(Settings.Role.DATA_EXECUTOR);
        if(count<1||count>1000000||settings.cloud()||settings.seed()||settings.migrate()||
            !settings.jdbc().matches("jdbc:mysql://127[.]0[.]0[.]1:[0-9]+/asap_test[?].+"))
            throw new IllegalArgumentException("Requires the disposable loopback test database");
        Files.createDirectory(export);
        try(var c=DriverManager.getConnection(settings.jdbc(),settings.dbUser(),settings.dbPassword())){
            try(var check=c.createStatement();var r=check.executeQuery(
                "SELECT 1 FROM asap_document WHERE bucket NOT IN ('sources','meta') LIMIT 1")){
                if(r.next())throw new IllegalStateException("Expected an unused scratch database");
            }
            Store db=Store.open(settings);
            var catalog=new Records(db,settings);
            catalog.initializeClassification();
            var mem=new Partition();
            mem.taxonomy=db.taxonomy();
            for(D f:db.all("fields"))mem.save("fields",f.s("fieldId"),f);
            for(D inst:db.all("institutions"))mem.save("institutions",inst.s("institutionId"),inst);
            for(int start=0;start<PEOPLE;start+=500){
                int from=start;
                db.tx(()->{
                    for(int i=from;i<from+500;i++){
                        D sample=OfflineCatalog.row(i);
                        D scholar=person(i).with("fieldIds",sample.ids("fields"),"institutionIds",sample.ids("institutions"));
                        mem.save("scholars",idFor(i),scholar);
                        db.save("scholars",idFor(i),scholar);
                    }
                    return null;
                });
            }
            var rules=new Governance(mem,new Records(mem,settings));
            var keep=Set.of("scholars","fields","institutions");
            c.setAutoCommit(false);
            try(var docs=c.prepareStatement("INSERT INTO asap_document VALUES ('achievements',?,?)");
                var works=c.prepareStatement("INSERT INTO asap_work VALUES (?,?,?,?,?,?,?,?,?,?)");
                var authors=c.prepareStatement("INSERT INTO asap_work_author VALUES (?,?,?,?,?,?)");
                var fields=c.prepareStatement("INSERT INTO asap_work_field VALUES (?,?)");
                var affiliations=c.prepareStatement("INSERT INTO asap_work_institution VALUES (?,?)")){
                for(int start=0;start<count;start+=1000){
                    mem.buckets.keySet().retainAll(keep);
                    Path tmp=export.resolve("batch.tmp");
                    try(var index=Files.newBufferedWriter(tmp)){
                        for(int i=start;i<Math.min(count,start+1000);i++){
                            D input=OfflineCatalog.row(i);
                            int first=i%PEOPLE,second=(first+1+i/PEOPLE*37)%PEOPLE;
                            input.put("authors",List.of(person(first),person(second)));
                            input.put("title",input.s("title")+" Topic"+(i%997)+" Area"+(i%31));
                            var result=rules.process(input,SOURCE,"synthetic/"+i,null,"","","",d());
                            if(!result.action().equals("INSERTED")||result.issue()!=null)throw new IllegalStateException("Governance rejected row "+i);
                            D row=result.record();
                            String id=row.s("achievementId");
                            add(docs,id,stringify(row));
                            add(works,SqlCatalog.workValues(id,row).toArray());
                            for(D a:row.rows("authors"))add(authors,id,a.n("order"),a.s("scholarId"),a.s("name"),a.s("contributorRole"),a.b("correspondingAuthor"));
                            for(D f:row.rows("fields"))add(fields,id,f.s("fieldId"));
                            for(D u:row.rows("institutions"))add(affiliations,id,u.s("institutionId"));
                            index.write(stringify(d("index",d("_id",id)))+"\n"+stringify(Index.Css.publicDoc(row))+"\n");
                        }
                    }
                    for(var stmt:List.of(docs,works,authors,fields,affiliations))stmt.executeBatch();
                    c.commit();
                    Files.move(tmp,export.resolve(start/1000+".ndjson"));
                    if(start%10000==0)System.out.println(time()+" published "+Math.min(count,start+1000));
                }
            }
            db.save("meta","analytics",d("revision",id("scale-")));
            System.out.println(time()+" complete "+count);
        }
    }
}
