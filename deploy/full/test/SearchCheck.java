package asap;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.index.*;
import org.apache.lucene.store.*;
import static asap.Json.*;

/** Offline regression check and optional comparison against another build on the same index. */
public class SearchCheck {
    static final int ROWS=Integer.getInteger("archive.test.rows",60000);
    static void build(Path path,int institutions,int fields)throws Exception{
        Files.createDirectory(path);
        var config=new IndexWriterConfig(new StandardAnalyzer()).setCommitOnClose(false);
        int workers=ROWS==60000?1:Math.min(8,Runtime.getRuntime().availableProcessors());
        if(ROWS>60000)config.setRAMBufferSizeMB(256);
        try(var dir=FSDirectory.open(path);var out=new IndexWriter(dir,config)){
            var pool=Executors.newFixedThreadPool(workers);
            try{
                var jobs=new ArrayList<Callable<Void>>();
                for(int j=0;j<workers;j++){
                    int start=(int)((long)j*ROWS/workers),end=(int)((long)(j+1)*ROWS/workers);
                    jobs.add(()->{addRange(out,start,end,institutions,fields);return null;});
                }
                for(var job:pool.invokeAll(jobs))job.get();
            }finally{pool.shutdownNow();}
            out.setLiveCommitData(Map.of("snapshot","2026-01-01 00:00:00","count",""+ROWS,"ready","yes","built","test").entrySet());
            out.commit();
        }
    }
    static void addRange(IndexWriter out,int start,int end,int institutions,int fields)throws Exception{
        for(int i=start;i<end;i++){
            String id="A-"+i;
            Build.add(out,id,d("achievementId",id,"visibility","PUBLIC","type","PAPER",
                "title",(i%2==0?"Neural":"Graph")+" models "+i,"year",2000+i%25,
                "authors",List.of(d("name","Researcher "+i)),"source",d("name","Example"),
                "institutions",List.of(d("institutionId","I"+(i%institutions),"name","College "+(i%institutions))),
                "fields",List.of(d("fieldId","F"+(i%fields),"name","Field "+(i%fields))),
                "paper",d("citationCount",i%50),"updatedAt","2026-01-01"));
            if(ROWS==60000&&i%10000==9999)out.flush();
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
            if(page.n("total")!=(25-i)*(ROWS/50))throw new AssertionError(params);
            digests.append(sha(bytes(page)));
        }
        Arrays.sort(times);
        System.out.printf(Locale.ROOT,"Unique year filters median %.3f ms %s%n",times[7]/1e6,sha(digests.toString()));
    }
    static void compareYears(Archive archive)throws Exception{
        // Cross-check the optimized counts against an independent filtered statistics scan.
        for(D q:List.of(d("q","neural","yearFrom",2003),d("q","neural","yearFrom",2011,"yearTo",2012),
                d("q","graph","yearTo",2019),d("yearTo",1999),d("yearFrom",2000,"yearTo",2024),
                d("fieldIds",List.of("F2"),"q","graph","yearFrom",2007,"yearTo",2020))){
            D page=archive.search(q.with("includeFacets",true));
            Totals expected=archive.aggregate(archive.query(q));
            if(page.n("total")!=expected.all.count||!expected.facets().equals(page.o("facets")))
                throw new AssertionError("Year counts differ: "+q);
            D plain=archive.search(q.with("includeFacets",false));
            if(plain.n("total")!=expected.all.count||plain.get("facets")!=null)
                throw new AssertionError("Wrong count without facets: "+q);
        }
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
        if(ROWS<60000||ROWS>20000000||ROWS%50!=0)throw new IllegalArgumentException("Use a multiple of 50 from 60000 to 20000000");
        Path path=Path.of(args[0]);
        boolean compact=Arrays.asList(args).contains("compact");
        int institutions=compact?7:6000;
        if(args.length>=2&&args[1].equals("build")){
            long start=System.nanoTime();
            build(path,institutions,compact?11:19);
            System.out.printf(Locale.ROOT,"Built %,d synthetic records in %.2f s%n",ROWS,(System.nanoTime()-start)/1e9);
            if(Arrays.asList(args).contains("build-only"))return;
        }
        var archive=new Archive(path,ROWS);
        D search=d("q","neural","includeFacets",true);
        differentFilters(archive,search);
        check(archive,"searchAchievements",search,ROWS/2);
        check(archive,"searchAchievements",search.with("page",2,"sort","citations_desc"),ROWS/2);
        check(archive,"searchAchievements",search.with("includeFacets",false),ROWS/2);
        check(archive,"searchAchievements",d("includeFacets",true),ROWS);
        check(archive,"listInstitutions",d("pageSize",100),institutions);
        check(archive,"listInstitutions",d("q","COLLEGE 56","page",2),compact?0:111);
        var totals=archive.aggregate(archive.query(search));
        if(!totals.facets().equals(archive.search(search).o("facets"))||totals.bylines!=ROWS/2
            ||totals.institution.map.size()!=(compact?7:3000)||totals.all.citations!=12L*ROWS)throw new AssertionError("Stats mismatch");
        compareYears(archive);
        System.out.println("PASS large facets, exact totals, pagination and statistics");
    }
}
