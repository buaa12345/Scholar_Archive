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
    // Stable low bits of the catalog column. A missing column denotes a legacy paper.
    static final List<String> KINDS=List.of("PAPER","PATENT","PROJECT","AWARD");
    static final int KIND_MASK=3, ABSTRACT=4, AFFILIATION=8, LINKED_AUTHOR=16;
    static final String FORMAT="catalog-1";
    static final String[] bounds={"","A-4","A-8","A-c",""};
    static final int limit=50000;
    static final Path base=Path.of("/data/openalex947/speed947");
    static void check(long total,String timestamp)throws IOException{
        D s=read(Files.readAllBytes(base.resolve("current.json")));
        if(!Files.exists(base.resolve("pause.after.batch"))||s.n("total")!=total||!s.s("time").equals(timestamp))
            throw new IOException("Snapshot changed or import not paused");
        reserve();
    }
    static void reserve()throws IOException{
        if(Files.getFileStore(Path.of(".")).getUsableSpace()<40L*1024*1024*1024)throw new IOException("Disk reserve reached");
    }
    static void facet(Document doc,String key,String id,String name){
        if(id.isBlank())return;
        doc.add(new StringField(key,id,Field.Store.NO));
        doc.add(new SortedSetDocValuesField(key,new BytesRef(id+"\t"+name)));
    }
    static void add(IndexWriter out,String id,D row)throws Exception{
        String kind=row.s("type");
        int flags=KINDS.indexOf(kind);
        if(!id.equals(row.s("achievementId"))||flags<0||!"PUBLIC".equals(row.s("visibility"))||
           !Records.visible(row)||Governance.simulated(row)||!row.s("isPublic","true").equalsIgnoreCase("true"))
             throw new IOException("Unexpected visibility or ID for "+id);
        D r=row.select("achievementId","title","year","type","updatedAt","abstractText","version","isSimulated","datePrecision","classificationVersion");
        String subtype=kind.toLowerCase(Locale.ROOT);
        D p=Governance.publicMetadata(row,subtype);
        boolean paper=kind.equals("PAPER");
        if(paper&&(!(p.get("citationCount") instanceof Number)||p.n("citationCount")<0))p.remove("citationCount");
        D source=row.o("source").select("name","recordUrl","collectedAt");
        r.put("source",source);r.put(subtype,p);
        Document doc=new Document();
        doc.add(new StringField("id",id,Field.Store.NO));
        doc.add(new StringField("kind",kind,Field.Store.NO));
        int year=(int)Records.year(row);
        if(year>0)r.put("year",year);
        doc.add(new IntPoint("year",year));
        doc.add(new NumericDocValuesField("year",year));
        doc.add(new NumericDocValuesField("citations",p.containsKey("citationCount")?p.n("citationCount"):-1));
        doc.add(new SortedDocValuesField("updated",new BytesRef(row.s("updatedAt"))));
        doc.add(new TextField("title",r.s("title"),Field.Store.NO));
        if(!r.s("abstractText").isBlank())flags|=ABSTRACT;
        String metadata=paper?p.s("keywords")+" "+p.s("doi")+" "+p.s("journalOrConference"):
            String.join(" ",p.values().stream().filter(Objects::nonNull).map(Object::toString).toList());
        doc.add(new TextField("body",r.s("abstractText")+" "+metadata,Field.Store.NO));
        var people=new ArrayList<D>();var names=new StringBuilder();
        for(D a:row.rows("authors")){
            if(a.s("name").isBlank())continue;
            if(!a.s("scholarId").isBlank())flags|=LINKED_AUTHOR;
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
            if(key.equals("institution")&&!refs.isEmpty())flags|=AFFILIATION;
        }
        doc.add(new NumericDocValuesField("catalog",flags));
        facet(doc,"source",source.s("name"),source.s("name"));
        doc.add(new StoredField("record",stringify(r)));
        out.addDocument(doc);
    }
    private static final String ELIGIBLE="w.visible=1 AND w.simulated=0 AND w.kind IN ('"+String.join("','",KINDS)+"')";
    private static final String TOTALS="SELECT COUNT(*),COALESCE(SUM(CASE WHEN w.kind='PAPER' THEN w.citations ELSE 0 END),0),"+
        "DATE_FORMAT(UTC_TIMESTAMP()+INTERVAL 8 HOUR,'%Y-%m-%d %H:%i:%s'),"+
        String.join(",",KINDS.stream().map(k->"SUM(w.kind='"+k+"')").toList())+
        " FROM asap_work w FORCE INDEX(ix_summary) WHERE "+ELIGIBLE+"; ";
    private static final String DOCUMENTS="SELECT d.id,w.kind,d.payload FROM asap_document d FORCE INDEX(PRIMARY) "+
        "STRAIGHT_JOIN asap_work w ON w.work_id=d.id WHERE d.bucket='achievements' AND "+ELIGIBLE;
    static final String CONSISTENT_SQL="SET TRANSACTION ISOLATION LEVEL REPEATABLE READ; "+
        "START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY; "+TOTALS+DOCUMENTS+" ORDER BY d.id; COMMIT;";
    private static Process mysql(String sql)throws IOException{
        return new ProcessBuilder("/usr/bin/mysql","--protocol=SOCKET","--default-character-set=utf8mb4","-NBr","--quick","scholar_947_bulk","-e",sql)
           .redirectError(ProcessBuilder.Redirect.INHERIT).start();
    }
    private static Snapshot header(BufferedReader in)throws IOException{
        String line=in.readLine();
        if(line==null)throw new IOException("Missing SQL totals");
        String[] fields=line.split("\t",-1);
        if(fields.length!=3+KINDS.size())throw new IOException("Malformed SQL totals");
        var counts=new LinkedHashMap<String,Long>();
        for(int i=0;i<KINDS.size();i++)counts.put(KINDS.get(i),Long.parseLong(fields[i+3]));
        return new Snapshot(Integer.parseInt(fields[0]),Long.parseLong(fields[1]),fields[2],counts);
    }
    private static IndexWriterConfig config(){
        var cfg=new IndexWriterConfig(new StandardAnalyzer()).setRAMBufferSizeMB(320).setCommitOnClose(false).setUseCompoundFile(false);
        return cfg.setMergePolicy(new TieredMergePolicy().setSegmentsPerTier(18).setMaxMergedSegmentMB(1024));
    }
    private static D document(String line)throws IOException{
        int split=line.indexOf('\t'),payload=line.indexOf('\t',split+1);
        if(split<1||payload<=split+1)throw new IOException("Malformed document row");
        D doc=read(line.substring(payload+1).getBytes(StandardCharsets.UTF_8));
        if(!line.substring(0,split).equals(doc.s("achievementId"))||!line.substring(split+1,payload).equals(doc.s("type")))
            throw new IOException("Work projection and document disagree");
        return doc;
    }
    private record Indexed(long references,long[] counts){}
    private static Indexed indexBatch(List<String> rows,IndexWriter out)throws Exception{
        long refs=0;
        long[] counts=new long[KINDS.size()];
        for(String line:rows){
            D doc=document(line);
            add(out,doc.s("achievementId"),doc);
            counts[KINDS.indexOf(doc.s("type"))]++;
            if(doc.s("type").equals("PAPER"))refs+=Math.max(0,doc.o("paper").n("citationCount"));
        }
        return new Indexed(refs,counts);
    }
    // An alternative to paused, checkpointed builds. A single read view is essential:
    // new UUIDs can sort before a previous cursor and records can be withdrawn.
    static Snapshot stream(BufferedReader in,IndexWriter out)throws Exception{
        Snapshot source=header(in);
        System.out.println("Source as of "+source.asOf()+" records="+source.records()+" "+source.byType()+" citations="+source.citations());
        int threads=Math.min(3,Math.max(1,Runtime.getRuntime().availableProcessors()-1));
        var workers=Executors.newFixedThreadPool(threads);
        var running=new ArrayDeque<Future<Indexed>>();
        long[] counts=new long[KINDS.size()];
        long refs=0;
        int count=0,checkpoint=limit;
        try{
            boolean eof=false;
            while(!eof||!running.isEmpty()){
                // One streaming SQL client. Bound queued data by both rows and characters.
                while(!eof&&running.size()<threads*2){
                    List<String> batch=new ArrayList<>(256);
                    for(int chars=0;chars<1_000_000&&batch.size()<256;){
                        String line=in.readLine();
                        if(line==null){eof=true;break;}
                        batch.add(line);
                        chars+=line.length();
                    }
                    if(!batch.isEmpty())running.add(workers.submit(()->indexBatch(batch,out)));
                }
                if(running.isEmpty())break;
                Indexed batch;
                try{batch=running.remove().get();}
                catch(ExecutionException ex){
                    if(ex.getCause() instanceof Exception cause)throw cause;
                    throw ex;
                }
                refs+=batch.references();
                for(int i=0;i<counts.length;i++){
                    counts[i]+=batch.counts()[i];
                    count+=Math.toIntExact(batch.counts()[i]);
                }
                if(count>=checkpoint){
                    reserve();
                    System.out.println(time()+" indexed="+count+" / "+source.records());
                    checkpoint+=limit;
                }
            }
        }finally{
            workers.shutdownNow();
            if(!workers.awaitTermination(60,TimeUnit.SECONDS))throw new IOException("Workers still active");
        }
        source.verifyTypes(counts);
        source.verify(out.getDocStats().numDocs,refs,source.asOf());
        return source;
    }
    private static Snapshot consistent()throws Exception{
        reserve();
        Path path=Files.createDirectory(Path.of("index"));
        try(var dir=FSDirectory.open(path);var out=new IndexWriter(dir,config())){
            Process m=mysql(CONSISTENT_SQL);
            try(var in=m.inputReader(StandardCharsets.UTF_8)){
                Snapshot source=stream(in,out);
                if(m.waitFor()!=0)throw new IOException("Snapshot transaction failed");
                reserve();
                out.setLiveCommitData(Map.of("format",FORMAT,"snapshot",source.asOf(),"count",""+source.records(),"built",time(),"ready","yes").entrySet());
                out.commit();
                return source;
            }finally{if(m.isAlive())m.destroy();}
        }
    }
    record Batch(String end,int count){}
    static Batch scan(IndexWriter out,String from,String until)throws Exception{
        if(!from.matches("[A-Za-z0-9_-]*"))throw new IOException("Invalid cursor");
        String sql="START TRANSACTION READ ONLY; "+DOCUMENTS+" AND d.id>'"+from+"' "+
            (until.isEmpty()?"":"AND d.id<='"+until+"' ")+"ORDER BY d.id LIMIT "+limit+"; COMMIT;";
        Process m=mysql(sql);
        int count=0;String last=from;
        try(var in=m.inputReader(StandardCharsets.UTF_8)){
            for(String line;(line=in.readLine())!=null;){
                D doc=document(line);last=doc.s("achievementId");
                add(out,last,doc);count++;
            }
            if(m.waitFor()!=0)throw new IOException("Read transaction failed");
        }finally{if(m.isAlive())m.destroy();}
        return new Batch(last,count);
    }
    public static void main(String[] args)throws Exception{
        Path manifest=Path.of("snapshot.json");
        if(Files.exists(manifest))throw new IOException("Use a fresh staging directory");
        if(args.length==1&&args[0].equals("--consistent")){
            consistent().save(manifest);
            return;
        }
        if(args.length!=2)throw new IllegalArgumentException("Pass --consistent or the frozen count and timestamp");
        long total=Long.parseLong(args[0]);String timestamp=args[1];
        check(total,timestamp);
        var workers=Executors.newFixedThreadPool(4);
        try(var dir=FSDirectory.open(Path.of("index"))){
            Map<String,String> meta=new TreeMap<>();
            if(DirectoryReader.indexExists(dir))try(var reader=DirectoryReader.open(dir)){
                meta.putAll(reader.getIndexCommit().getUserData());
                if(!FORMAT.equals(meta.get("format")))throw new IOException("Start a fresh build for the new catalog format");
                if(!timestamp.equals(meta.get("snapshot"))||reader.numDocs()!=Integer.parseInt(meta.get("count")))throw new IOException("Snapshot mismatch");
            }
            meta.put("snapshot",timestamp);meta.put("format",FORMAT);
            try(var out=new IndexWriter(dir,config())){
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
        check(total,timestamp);
        Process m=mysql("START TRANSACTION READ ONLY; "+TOTALS+"COMMIT;");
        try(var in=m.inputReader(StandardCharsets.UTF_8)){
            Snapshot source=header(in);
            if(m.waitFor()!=0||source.records()!=total)throw new IOException("Frozen source total mismatch");
            check(total,timestamp);
            new Snapshot(source.records(),source.citations(),timestamp,source.byType()).save(manifest);
        }finally{if(m.isAlive())m.destroy();}
    }
}
