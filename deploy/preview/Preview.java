package asap;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import java.net.*;
import com.sun.net.httpserver.*;
import static asap.Json.*;
import static asap.Wire.*;

// The HTTP process never holds MySQL credentials. Only preselected public records enter its catalog.
public final class Preview implements Store {
    private final Map<String,NavigableMap<String,D>> tables=new HashMap<>();
    private final Discovery discovery;
    private final String asOf;
    private final int count;
    private static final Path file=Path.of("feed/public.jsonl");
    private static final Path totals=Path.of("feed/status.json");
    private static final Set<String> allowed=Set.of("searchAchievements","getAchievement","listRelatedAchievements","suggestSearch",
        "listScholars","getScholarPortal","listScholarAchievements","listFields","listInstitutions","getStatsOverview",
        "getFieldStats","getInstitutionStats","getStatsDashboard","getHotTopics","getCoauthorNetwork");
    private static final Settings settings=Settings.env(Settings.Role.GATEWAY);
    private static final Contract contract=new Contract(settings.contract());
    private static final Gateway web=new Gateway(settings);
    private static final Semaphore busy=new Semaphore(3);
    private static volatile Preview live;
    private static volatile long stamp;
    private void add(String table,String key,D row){
        if(!key.isBlank())tables.computeIfAbsent(table,k->new TreeMap<>()).putIfAbsent(key,row);
    }
    private NavigableMap<String,D> rows(String table){return tables.getOrDefault(table,Collections.emptyNavigableMap());}
    public D find(String table,String key){var v=rows(table).get(key);return v==null?null:new D(v);}
    public List<D> all(String table){return rows(table).values().stream().map(D::new).toList();}
    public List<Entry> after(String t,String cursor,int limit){return rows(t).tailMap(cursor,false).entrySet().stream()
        .limit(limit).map(e->new Entry(e.getKey(),new D(e.getValue()))).toList();}
    public <T>T tx(Supplier<T> fn){return fn.get();}
    public <T>T readSnapshot(Supplier<T> fn){return fn.get();}
    public void save(String b,String id,D doc){throw new UnsupportedOperationException();}
    public void delete(String b,String id){throw new UnsupportedOperationException();}
    public D portalFor(String id){return null;}
    Preview(long mtime)throws Exception{
        asOf=time(mtime);
        try(var in=Files.newBufferedReader(file)){
            for(String line;(line=in.readLine())!=null;){
                D row=read(line.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                if(!Records.visible(row)||Governance.simulated(row)||!row.s("visibility").equals("PUBLIC"))continue;
                String id=row.s("achievementId");
                if(id.isBlank()||row.s("title").isBlank())continue;
                D work=row.select("achievementId","type","title","year","fields","authors","institutions","source","updatedAt","paper",
                    "project","patent","award","abstractText","version","isSimulated","datePrecision","classificationVersion");
                var authors=new ArrayList<D>();
                for(var a:work.rows("authors")){
                    D author=a.select("name","scholarId","role","position","isCorresponding","corresponding");
                    if(author.s("name").isBlank())continue;
                    String sid=author.s("scholarId");
                    if(!sid.isBlank())add("scholars",sid,d("scholarId",sid,"name",author.s("name"),"title","Publication author",
                      "fieldIds",List.of(),"institutionIds",List.of(),"bindingStatus","NO_PORTAL"));
                    authors.add(author);
                }
                work.put("authors",authors);
                for(D ref:work.rows("fields"))add("fields",ref.s("fieldId"),ref.select("fieldId","name"));
                for(D ref:work.rows("institutions"))add("institutions",ref.s("institutionId"),ref.select("institutionId","name"));
                add("achievements",id,work);
                add("searchIndex",id,Records.summary(work).with("abstractText",work.s("abstractText")));
            }
        }
        count=rows("achievements").size();
        if(count==0)throw new IllegalStateException("empty public catalog");
        add("meta","index",d("updated",asOf));add("meta","analytics",d("revision",asOf));
        discovery=new Discovery(this,new Records(this,settings),new Index.Local(this));
    }
    static void refresh(){
        try{long t=Files.getLastModifiedTime(file).toMillis();if(t!=stamp){live=new Preview(t);stamp=t;System.out.println("Published sample "+live.count+" at "+live.asOf);}}
        catch(Exception e){if(live==null)throw new IllegalStateException(e);System.err.println("Keeping last snapshot: "+e.getClass().getSimpleName());}
    }
    Response run(Request req){
        String path=req.path(),trace=id("tr_");
        if(!Set.of("GET","HEAD").contains(req.method()))return Response.json(405,d("code",40501,"msg","Read-only preview"));
        if(path.equals("/healthz")){
            D progress=d();
            try{progress=read(Files.readAllBytes(totals)).select("time","total");}catch(Exception ignored){}
            return Response.json(200,d("status","UP","readOnly",true,"records",count,"authors",rows("scholars").size(),"asOf",asOf,"import",progress));
        }
        if(path.equals("/")||path.equals("/index.html")||path.startsWith("/assets/")||path.startsWith("/reference/"))return web.run(req);
        if(!path.startsWith("/api/v1/")||path.startsWith("/api/v1/admin/"))return Response.json(404,d("code",40401));
        if(!busy.tryAcquire())return Response.json(503,d("code",50301,"msg","Busy. Try again shortly."));
        try{
            var match=contract.match("GET",path);var r=match.route();
            if(!allowed.contains(r.op())||(r.bearer()&&!r.optional()))throw ApiError.missing();
            var call=new Call(req,r.op(),trace,match.p(),contract.query(r,parameters(req.query())),d(),Map.of(),null);
            var out=discovery.run(call);
            return Response.json(out.status(),d("code",0,"data",out.value(),"msg","success","traceId",trace));
        }catch(ApiError e){return Response.json(e.status(),d("code",e.code,"msg",e.getMessage(),"traceId",trace));}
        finally{busy.release();}
    }
    public static void main(String[] args)throws Exception{
        refresh();
        var server=HttpServer.create(new InetSocketAddress(settings.bind(),settings.port()),48);
        server.setExecutor(new ThreadPoolExecutor(5,5,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(36),new ThreadPoolExecutor.CallerRunsPolicy()));
        server.createContext("/",ex->{
            try{
                var uri=ex.getRequestURI();
                Response result;
                try{result=uri.toString().length()>3000?Response.json(414,d()):live.run(new Request(ex.getRequestMethod(),uri.getPath(),uri.getRawQuery(),Map.of(),new byte[0],""));}
                catch(Exception e){System.err.println(e.getClass().getSimpleName());result=Response.json(500,d("code",50001,"msg","Request failed"));}
                result.headers().forEach((k,v)->ex.getResponseHeaders().set(k,v));
                ex.getResponseHeaders().set("X-Content-Type-Options","nosniff");
                ex.getResponseHeaders().set("Cache-Control","no-store");
                ex.getResponseHeaders().set("Referrer-Policy","no-referrer");
                boolean head=ex.getRequestMethod().equals("HEAD");
                ex.sendResponseHeaders(result.status(),head?-1:result.body().length);
                if(!head)ex.getResponseBody().write(result.body());
            }finally{ex.close();}
        });
        server.start();
        Executors.newSingleThreadScheduledExecutor().scheduleWithFixedDelay(Preview::refresh,30,30,TimeUnit.SECONDS);
    }
}
