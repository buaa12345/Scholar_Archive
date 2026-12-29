package asap;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.document.*;
import org.apache.lucene.index.*;
import org.apache.lucene.store.*;
import org.apache.lucene.util.BytesRef;
import static asap.Json.*;

public final class Build {
    static final String[] bounds={"","A-4","A-8","A-c",""};
    static final int limit=50000;
    static final Path base=Path.of("/data/openalex947/speed947");
    static void check(long total,String timestamp)throws IOException{
        D s=read(Files.readAllBytes(base.resolve("current.json")));
        if(!Files.exists(base.resolve("pause.after.batch"))||s.n("total")!=total||!s.s("time").equals(timestamp))
            throw new IOException("Snapshot changed or import not paused");
        if(Files.getFileStore(Path.of(".")).getUsableSpace()<40L*1024*1024*1024)throw new IOException("Disk reserve reached");
    }
    static void facet(Document doc,String key,String id,String name){
        if(id.isBlank())return;
        doc.add(new StringField(key,id,Field.Store.NO));
        doc.add(new SortedSetDocValuesField(key,new BytesRef(id+"\t"+name)));
    }
    static void add(IndexWriter out,String id,D row)throws Exception{
        if(!id.equals(row.s("achievementId"))||!"PAPER".equals(row.s("type"))||!"PUBLIC".equals(row.s("visibility"))||
           !Records.visible(row)||Governance.simulated(row)||!row.s("isPublic","true").equalsIgnoreCase("true"))
             throw new IOException("Unexpected visibility or ID for "+id);
        D r=row.select("achievementId","title","year","type","updatedAt","abstractText","version","isSimulated","datePrecision","classificationVersion");
        D p=row.o("paper").select("doi","publicationYear","publicationDate","volume","issue","pages","citationCount","journalOrConference","keywords");
        D source=row.o("source").select("name","recordUrl","collectedAt");
        r.put("source",source);r.put("paper",p);
        Document doc=new Document();
        doc.add(new StringField("id",id,Field.Store.NO));
        int year=(int)Records.year(row);
        doc.add(new IntPoint("year",year));
        doc.add(new NumericDocValuesField("year",year));
        doc.add(new NumericDocValuesField("citations",p.n("citationCount")));
        doc.add(new SortedDocValuesField("updated",new BytesRef(row.s("updatedAt"))));
        doc.add(new TextField("title",r.s("title"),Field.Store.NO));
        doc.add(new TextField("body",r.s("abstractText")+" "+p.s("keywords")+" "+p.s("doi")+" "+p.s("journalOrConference"),Field.Store.NO));
        var people=new ArrayList<D>();var names=new StringBuilder();
        for(D a:row.rows("authors")){
            if(a.s("name").isBlank())continue;
            people.add(a.select("name","contributorRole","correspondingAuthor","authorOrder"));
            names.append(a.s("name")).append(' ');
        }
        r.put("authors",people);
        doc.add(new TextField("author",names.toString(),Field.Store.NO));
        doc.add(new NumericDocValuesField("bylines",people.size()));
        for(String key:List.of("field","institution")){
            var refs=new LinkedHashMap<String,D>();
            for(D a:row.rows(key+"s")){
                String k=a.s(key+"Id");
                if(!k.isBlank()&&refs.putIfAbsent(k,a.select(key+"Id","name"))==null){
                    facet(doc,key,k,a.s("name"));doc.add(new TextField("tags",a.s("name"),Field.Store.NO));
                }
            }
            r.put(key+"s",refs.values());
        }
        facet(doc,"source",source.s("name"),source.s("name"));
        doc.add(new StoredField("record",stringify(r)));
        out.addDocument(doc);
    }
    record Batch(String end,int count){}
    static Batch scan(IndexWriter out,String from,String until)throws Exception{
        if(!from.matches("[A-Za-z0-9_-]*"))throw new IOException("Invalid cursor");
        String sql="START TRANSACTION READ ONLY; SELECT d.id,d.payload FROM asap_document d FORCE INDEX(PRIMARY) "+
            "STRAIGHT_JOIN asap_work w ON w.work_id=d.id WHERE d.bucket='achievements' AND d.id>'"+from+"' "+
            (until.isEmpty()?"":"AND d.id<='"+until+"' ")+"AND w.visible=1 AND w.simulated=0 AND w.kind='PAPER' ORDER BY d.id LIMIT "+limit+"; COMMIT;";
        Process m=new ProcessBuilder("/usr/bin/mysql","--protocol=SOCKET","--default-character-set=utf8mb4","-NBr","--quick","scholar_947_bulk","-e",sql)
           .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        int count=0;String last=from;
        try(var in=m.inputReader(StandardCharsets.UTF_8)){
            for(String line;(line=in.readLine())!=null;){
                int split=line.indexOf('\t');last=line.substring(0,split);
                add(out,last,read(line.substring(split+1).getBytes(StandardCharsets.UTF_8)));count++;
            }
            if(m.waitFor()!=0)throw new IOException("Read transaction failed");
        }finally{if(m.isAlive())m.destroy();}
        return new Batch(last,count);
    }
    public static void main(String[] args)throws Exception{
        long total=Long.parseLong(args[0]);String timestamp=args[1];
        check(total,timestamp);
        var workers=Executors.newFixedThreadPool(4);
        try(var dir=FSDirectory.open(Path.of("index"))){
            Map<String,String> meta=new TreeMap<>();
            if(DirectoryReader.indexExists(dir))try(var reader=DirectoryReader.open(dir)){
                meta.putAll(reader.getIndexCommit().getUserData());
                if(!timestamp.equals(meta.get("snapshot"))||reader.numDocs()!=Integer.parseInt(meta.get("count")))throw new IOException("Snapshot mismatch");
            }
            meta.put("snapshot",timestamp);
            var cfg=new IndexWriterConfig(new StandardAnalyzer()).setRAMBufferSizeMB(320).setCommitOnClose(false).setUseCompoundFile(false);
            var policy=new TieredMergePolicy().setSegmentsPerTier(18).setMaxMergedSegmentMB(1024);
            cfg.setMergePolicy(policy);
            try(var out=new IndexWriter(dir,cfg)){
                while(!"yes".equals(meta.get("ready"))){
                    check(total,timestamp);
                    var jobs=new TreeMap<Integer,Future<Batch>>();
                    for(int i=0;i<4;i++){
                        String from=meta.getOrDefault("cursor"+i,bounds[i]),to=bounds[i+1];
                        if(!from.equals("!"))jobs.put(i,workers.submit(()->scan(out,from,to)));
                    }
                    if(jobs.isEmpty()){
                        if(out.getDocStats().numDocs!=total)throw new IOException("Count mismatch");
                        meta.put("ready","yes");meta.put("built",time());
                    }
                    for(var j:jobs.entrySet()){
                        var b=j.getValue().get();
                        meta.put("cursor"+j.getKey(),b.count()<limit?"!":b.end());
                    }
                    check(total,timestamp);
                    int n=out.getDocStats().numDocs;
                    meta.put("count",""+n);
                    out.setLiveCommitData(new TreeMap<>(meta).entrySet());out.commit();
                    System.out.println(time()+" committed="+n+" / "+total+" ready="+meta.get("ready"));
                }
            }
        }finally{workers.shutdownNow();}
    }
}
