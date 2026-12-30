package asap;

import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.index.*;
import org.apache.lucene.search.*;
import org.apache.lucene.store.*;
import static asap.Json.*;

/** Synthetic MySQL client output only. No network connection or external data source. */
public final class SourceCheck {
    private static final String WHEN="2026-01-02 03:04:05";
    private static String row(String id,String visibility){
        return id+"\tPAPER\t"+stringify(d("achievementId",id,"type","PAPER","visibility",visibility,
            "isSimulated",false,"year",2024,"title","Synthetic row "+id,
            "paper",d("citationCount",3),"source",d("name","Test")))+"\n";
    }
    private static void check(String rows,boolean valid)throws Exception{
        check(rows,valid,"2\t0\t0\t0");
    }
    private static void check(String rows,boolean valid,String breakdown)throws Exception{
        try(var dir=new ByteBuffersDirectory();
            var out=new IndexWriter(dir,new IndexWriterConfig(new StandardAnalyzer()).setCommitOnClose(false))){
            try{
                var source=Build.stream(new BufferedReader(new StringReader("2\t6\t"+WHEN+"\t"+breakdown+"\n"+rows)),out);
                if(!valid)throw new AssertionError("Invalid snapshot accepted");
                source.verify(2,6,WHEN);
                try{source.verify(2,6,"2026-01-02 03:04:06");throw new AssertionError("Wrong snapshot accepted");}
                catch(IOException expected){}
            }catch(IOException e){if(valid)throw e;}
        }
    }
    private static void coalescing()throws Exception{
        var cache=new PublicQueries();
        var key=new PublicQueries.Key("searchAchievements","/search","{}");
        var calls=new AtomicInteger();
        var group=Executors.newFixedThreadPool(12);
        try{
            var start=new CyclicBarrier(12);
            var jobs=new ArrayList<Future<String>>();
            for(int i=0;i<12;i++)jobs.add(group.submit(()->{
                start.await(5,TimeUnit.SECONDS);
                return stringify(cache.get(key,()->d("total",calls.incrementAndGet())));
            }));
            for(var job:jobs)if(!job.get(10,TimeUnit.SECONDS).equals("{\"total\":1}"))throw new AssertionError("Repeated work");
            if(calls.get()!=1)throw new AssertionError("Repeated lookup");
            var other=new PublicQueries.Key("searchAchievements","/search","{\"page\":2}");
            try{cache.get(other,()->{throw ApiError.missing();});throw new AssertionError("Lost error");}
            catch(ApiError expected){if(expected.status()!=404)throw expected;}
            if(!stringify(cache.get(other,()->d("total",2))).equals("{\"total\":2}"))throw new AssertionError("Cached failure");
        }finally{group.shutdownNow();}
    }
    @SuppressWarnings("deprecation")
    private static void sparseGroups()throws Exception{
        try(var dir=new ByteBuffersDirectory();
            var writer=new IndexWriter(dir,new IndexWriterConfig(new StandardAnalyzer()).setMergePolicy(NoMergePolicy.INSTANCE))){
            D a=d("fieldId","F1","name","First"),b=d("fieldId","F2","name","Second");
            for(int i=0;i<8;i++){
                String key="A-"+i;
                D doc=d("achievementId",key,"type","PAPER","visibility","PUBLIC","title","Shared",
                    "year",i==0?0:2019+i%3,"isSimulated",false,"source",d("name","Test"),
                    "fields",i==1?List.of(a,b):i%3==1?List.of():List.of(b));
                Build.add(writer,key,doc);
                if(i==3)writer.flush();
            }
            try(var reader=DirectoryReader.open(writer)){
                var searcher=new IndexSearcher(reader);
                Totals global=Totals.snapshot(reader);
                searcher.search(new MatchAllDocsQuery(),global);
                global.release();
                Totals indexed=new FacetSearch(reader).search(new TermQuery(new Term("title","shared")),global.facetManager());
                if(!indexed.facets().equals(global.facets()))throw new AssertionError("Missing or multiple labels lost");
                Totals dated=indexed.slice(2019,2020);
                if(dated.all.count!=5||dated.field.map.get("F1").count!=1||dated.field.map.get("F2").count!=3)
                    throw new AssertionError("Wrong dated selection "+dated.facets());
            }
        }
    }
    public static void main(String[] args)throws Exception{
        String first=row("A-1","PUBLIC"),second=row("A-2","PUBLIC");
        check(first+second,true);
        check(first+second,false,"1\t1\t0\t0"); // Same total and citations, wrong breakdown.
        check(first+second.replace("\tPAPER\t","\tAWARD\t"),false);
        check(first,false);
        check(first+row("A-2","PRIVATE"),false);
        check(first+second.replace("\"citationCount\":3","\"citationCount\":2"),false);
        coalescing();
        sparseGroups();
        System.out.println("PASS source totals, visibility, dates, concurrent reuse and retry");
    }
}
