package asap;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.index.*;
import org.apache.lucene.store.*;
import static asap.Json.*;

/** Generated metadata in a temporary store, never a live database or a live adapter. */
public final class MixedCheck {
    static void check(boolean ok,Object message){if(!ok)throw new AssertionError(message);}
    static D ingest(Store store,Governance rules,ObjectsStore objects,D raw){
        String type=raw.s("type"),key=raw.s("sourceIdentifier");
        D source=d("sourceId","test-"+type,"adapter","template","supportedTypes",List.of(type),"name","Fixture");
        var file=new Wire.Part("file","records.json","application/json",bytes(List.of(raw)));
        ImportFiles.stage(file,key,source,objects);
        D row=obj(list(Json.parse(objects.get(ImportFiles.batchKey(key,0)))).get(0));
        var first=store.tx(()->rules.process(row,source,key,null,"","","",d()));
        check(first.action().equals("INSERTED"),first);
        var replay=store.tx(()->rules.process(row,source,key,null,"","","",d()));
        check(replay.action().equals("UNCHANGED"),replay);
        return first.record();
    }
    static D api(Archive a,String path,String query)throws Exception{
        var reply=a.handle(new Wire.Request("GET","/api/v1/"+path,query,Map.of(),new byte[0],""));
        D result=read(reply.body());
        check(reply.status()==200&&result.n("code")==0,result);
        return result.o("data");
    }
    public static void main(String[] args)throws Exception{
        Path root=Files.createDirectory(Path.of(args[0])),path=root.resolve("index");
        Store store=new Store.Filesystem(root.resolve("store"));
        ReferenceData.install(store);
        var rules=new Governance(store,new Records(store,null));
        rules.ensureKeys();
        var objects=new ObjectsStore.Local(root.resolve("files"));
        D common=d("authors",List.of("Synthetic contributor"),"year",2024,"fields",List.of("F0812"),
            "institutions",List.of("I-BUAA"),"source",d("name","Fixture","recordUrl","https://example.org/record"));
        D article=common.with("type","PAPER");
        var rows=List.of(
            article.with("title","Aurora mapping","sourceIdentifier","missing","paper",d("publicationYear",2024)),
            article.with("title","Aurora spectra","sourceIdentifier","zero","paper",d("publicationYear",2024,"citationCount",0)),
            article.with("title","Aurora light","sourceIdentifier","known","year",2023,"paper",d("publicationYear",2023,"citationCount",8),"abstractText","A synthetic abstract."),
            common.with("title","Aurora device","sourceIdentifier","invention","type","PATENT",
                "patent",d("jurisdiction","XX","publicationNumber","XX900123","publicationDate","2024-03-11")),
            common.with("title","Aurora project","sourceIdentifier","grant","type","PROJECT","year",2023,
                "project",d("fundingSource","Fixture Fund","projectNumber","TEST009","startDate","2023")),
            common.with("title","Aurora medal","sourceIdentifier","prize","type","AWARD",
                "award",d("awardName","Polar Medal","awardingBody","Test Academy","awardDate","2024")));
        String when="2026-01-01 00:00:00";
        var stream=new StringBuilder("6\t8\t"+when+"\t3\t1\t1\t1\n");
        var docs=new ArrayList<D>();
        for(D raw:rows){
            D doc=ingest(store,rules,objects,raw);
            String subtype=lower(doc.s("type"));
            doc.put(subtype,doc.o(subtype).with("_private","secret"));
            docs.add(doc);
            stream.append(doc.s("achievementId")).append('\t').append(doc.s("type")).append('\t').append(stringify(doc)).append('\n');
        }
        try(var dir=FSDirectory.open(path);var out=new IndexWriter(dir,new IndexWriterConfig(new StandardAnalyzer()))){
            Build.stream(new BufferedReader(new StringReader(stream.toString())),out).save(root.resolve("snapshot.json"));
            for(D doc:docs)for(D hidden:List.of(doc.with("isSimulated",true),doc.with("visibility","PRIVATE"),doc.with("type","UNKNOWN"))){
                try{Build.add(out,hidden.s("achievementId"),hidden);throw new AssertionError("Ineligible row");}
                catch(IOException expected){}
            }
            out.setLiveCommitData(Map.of("snapshot",when,"format",Build.FORMAT,"count","6","ready","yes","built","offline").entrySet());
        }
        var archive=Archive.open(path,root.resolve("snapshot.json").toString());
        Snapshot saved=Snapshot.load(root.resolve("snapshot.json"));
        check(saved.byType().equals(Map.of("PAPER",3L,"PATENT",1L,"PROJECT",1L,"AWARD",1L)),saved);
        try{saved.verifyTypes(new long[]{3,2,1,0});throw new AssertionError("Wrong type accepted");}
        catch(IOException expected){}
        D stats=api(archive,"stats/dashboard","");
        check(stats.n("achievementCount")==6&&stats.n("paperCitationCount")==8,stats);
        D coverage=stats.o("paperCoverage");
        check(coverage.n("total")==3&&coverage.n("citations")==2&&coverage.n("abstracts")==1&&coverage.n("affiliations")==3,coverage);
        check(stats.rows("byType").equals(stats.o("institutions").rows("list").get(0).rows("byType")),stats);
        for(D type:stats.rows("byType")){
            String kind=type.s("type");
            D data=api(archive,"search/achievements","types="+kind+"&includeFacets=true");
            check(data.n("total")==type.n("count")&&type.n("count")==(kind.equals("PAPER")?3:1),data);
            D detail=archive.find(data.rows("list").get(0).s("achievementId"));
            check(!detail.o(lower(kind)).isEmpty()&&!stringify(detail).contains("secret"),detail);
        }
        for(String term:List.of("XX900123","TEST009","Polar"))
            check(api(archive,"search/achievements","q="+term).n("total")==1,term);
        check(api(archive,"search/achievements","types=PROJECT&types=AWARD").n("total")==2,"Multiple types");
        check(api(archive,"stats/dashboard","types=PROJECT").n("achievementCount")==1,"Statistics filter");
        D base=d("q","aurora","includeFacets",true);
        archive.search(base);
        D sliced=archive.search(base.with("yearFrom",2024));
        check(sliced.n("total")==4&&sliced.o("facets").rows("types").size()==3,sliced);
        check(sliced.o("facets").equals(archive.aggregate(archive.query(base.with("yearFrom",2024))).facets()),sliced);
        var sorted=archive.search(d("sort","citations_desc")).rows("list");
        check(sorted.get(0).n("citationCount")==8&&sorted.get(1).get("citationCount")!=null&&sorted.get(2).get("citationCount")==null,sorted);
        for(String q:List.of("","q=aurora"))check(api(archive,"discovery/timeline",q).n("total")==3,"Paper scope");
        check(DiscoveryViews.galaxy(archive,docs.get(0).s("achievementId")).rows("items").stream().allMatch(x->x.s("type").equals("PAPER")),"Non-paper neighbor");
        try{DiscoveryViews.galaxy(archive,docs.get(3).s("achievementId"));throw new AssertionError("Patent center");}
        catch(ApiError expected){check(expected.status()==404,expected);}
        System.out.println("PASS four types, authorized file staging, replay, visibility, filters, coverage and discovery scope");
    }
}
