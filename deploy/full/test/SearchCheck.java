package asap;

import java.nio.file.*;
import java.util.*;
import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.index.*;
import org.apache.lucene.store.*;
import static asap.Json.*;

/** Offline regression check and optional comparison against another build on the same index. */
public class SearchCheck {
    static final int ROWS=60000;
    static void build(Path path,int institutions,int fields)throws Exception{
        Files.createDirectory(path);
        try(var dir=FSDirectory.open(path);var out=new IndexWriter(dir,new IndexWriterConfig(new StandardAnalyzer()))){
            for(int i=0;i<ROWS;i++){
                String id="A-"+i;
                Build.add(out,id,d("achievementId",id,"visibility","PUBLIC","type","PAPER",
                    "title",(i%2==0?"Neural":"Graph")+" models "+i,"year",2000+i%25,
                    "authors",List.of(d("name","Researcher "+i)),"source",d("name","Example"),
                    "institutions",List.of(d("institutionId","I"+(i%institutions),"name","College "+(i%institutions))),
                    "fields",List.of(d("fieldId","F"+(i%fields),"name","Field "+(i%fields))),
                    "paper",d("citationCount",i%50),"updatedAt","2026-01-01"));
                if(i%10000==9999)out.flush();
            }
            out.setLiveCommitData(Map.of("snapshot","2026-01-01 00:00:00","count",""+ROWS,"ready","yes","built","test").entrySet());
        }
    }
    static void differentFilters(Archive archive,D query)throws Exception{
        long[] times=new long[15];
        StringBuilder digests=new StringBuilder();
        for(int i=0;i<18;i++){
            D params=query.with("yearFrom",2000+i);
            long start=System.nanoTime();
            D page=archive.search(params);
            if(i>=3)times[i-3]=System.nanoTime()-start;
            if(page.n("total")!=(25-i)*1200)throw new AssertionError(params);
            digests.append(sha(bytes(page)));
        }
        Arrays.sort(times);
        System.out.printf(Locale.ROOT,"Unique year filters median %.3f ms %s%n",times[7]/1e6,sha(digests.toString()));
    }
    static void check(Archive archive,String operation,D params,long total)throws Exception{
        long[] times=new long[15];
        String digest=null;
        for(int i=-3;i<times.length;i++){
            long t=System.nanoTime();
            D result=archive.run(operation,d(),params);
            if(i>=0)times[i]=System.nanoTime()-t;
            String hash=sha(bytes(result));
            if(result.n("total")!=total||digest!=null&&!digest.equals(hash))throw new AssertionError(params);
            digest=hash;
        }
        Arrays.sort(times);
        System.out.printf(Locale.ROOT,"%s %s median %.3f ms %s%n",operation,params,times[7]/1e6,digest);
    }
    public static void main(String[] args)throws Exception{
        Path path=Path.of(args[0]);
        boolean compact=Arrays.asList(args).contains("compact");
        int institutions=compact?7:6000;
        if(args.length>=2&&args[1].equals("build"))build(path,institutions,compact?11:19);
        var archive=new Archive(path,ROWS);
        D search=d("q","neural","includeFacets",true);
        differentFilters(archive,search);
        check(archive,"searchAchievements",search,30000);
        check(archive,"searchAchievements",search.with("page",2,"sort","citations_desc"),30000);
        check(archive,"searchAchievements",search.with("includeFacets",false),30000);
        check(archive,"searchAchievements",d("includeFacets",true),ROWS);
        check(archive,"listInstitutions",d("pageSize",100),institutions);
        check(archive,"listInstitutions",d("q","COLLEGE 56","page",2),compact?0:111);
        var totals=archive.aggregate(archive.query(search));
        if(!totals.facets().equals(archive.search(search).o("facets"))||totals.bylines!=30000
            ||totals.institution.map.size()!=(compact?7:3000)||totals.all.citations!=720000)throw new AssertionError("Stats mismatch");
        System.out.println("PASS large facets, exact totals, pagination and statistics");
    }
}
