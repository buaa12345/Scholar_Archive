package asap;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.document.IntPoint;
import org.apache.lucene.index.*;
import org.apache.lucene.store.*;
import org.apache.lucene.search.*;
import org.apache.lucene.util.BytesRef;
import static org.apache.lucene.search.BooleanClause.Occur.*;
import static asap.Json.*;
import static asap.Wire.*;
import static asap.Totals.positive;

public final class Archive {
    final Settings settings=Settings.env(Settings.Role.GATEWAY);
    final Gateway web=new Gateway(settings);
    final Contract contract=new Contract(settings.contract());
    final DirectoryReader reader;
    final IndexSearcher searcher;
    private final IndexSearcher facetSearch;
    final StandardAnalyzer analyzer=new StandardAnalyzer();
    final D stamp;
    final Totals global;
    private final PublicQueries responses=new PublicQueries();
    // Large directories retain top buckets only. Small ones can share exact counts across years.
    record Facets(long count,D groups,Totals breakdown){}
    final Map<Query,FutureTask<Facets>> facets=Collections.synchronizedMap(new LinkedHashMap<>(32,.75f,true){
        protected boolean removeEldestEntry(Map.Entry<Query,FutureTask<Facets>> entry){return size()>32;}
    });
    final Map<Query,Totals> cache=Collections.synchronizedMap(new LinkedHashMap<>(32,.75f,true){
        protected boolean removeEldestEntry(Map.Entry<Query,Totals> entry){return size()>24;}
    });
    static Archive open(Path path,String expected)throws IOException{
        // Keep numeric arguments for existing offline fixtures and legacy units.
        if(expected.matches("[0-9]+"))return new Archive(path,Integer.parseInt(expected));
        var source=Snapshot.load(Path.of(expected));
        var live=new Archive(path,source.records());
        source.verify(live.reader.numDocs(),live.global.all.citations,live.stamp.s("asOf"));
        source.verifyTypes(Arrays.stream(live.global.types).mapToLong(bucket->bucket.count).toArray());
        return live;
    }
    Archive(Path path,int required)throws IOException{
        reader=DirectoryReader.open(FSDirectory.open(path));
        var info=reader.getIndexCommit().getUserData();
        if(!"yes".equals(info.get("ready"))||required!=reader.numDocs()||!String.valueOf(required).equals(info.get("count")))
            throw new IOException("Incomplete index");
        searcher=new IndexSearcher(reader);
        facetSearch=new FacetSearch(reader);
        stamp=d("asOf",info.get("snapshot"),"dataVersion","full-"+reader.numDocs()+"-"+info.get("built"),
            "classificationVersion","as published","algorithmVersion","Lucene 9","dataScope","REAL","stale",false);
        global=aggregate(new MatchAllDocsQuery());
        if(global.legacy!=0&&(global.legacy!=required||info.containsKey("format")))throw new IOException("Mixed catalog formats");
        if(global.all.count!=required||global.undated+global.all.years.values().stream().mapToLong(l->l).sum()!=required)
            throw new IOException("Statistics mismatch");
        System.out.println("Verified records="+global.all.count+" citations="+global.all.citations+" authorships="+global.bylines+" fields="+global.field.map.size()+" institutions="+global.institution.map.size());
    }
    @SuppressWarnings("deprecation")
    Totals aggregate(Query query)throws IOException{
        if(query instanceof MatchAllDocsQuery&&global!=null)return global;
        Totals existing=cache.get(query);
        if(existing!=null)return existing;
        var t=query instanceof MatchAllDocsQuery?Totals.snapshot(reader):new Totals();
        searcher.search(query,t);t.release();
        if(t.institution.map.size()+t.field.map.size()<1500)cache.put(query,t);
        return t;
    }
    private Facets collectFacets(Query query)throws IOException{
        Totals t=query instanceof MatchAllDocsQuery?global:cache.get(query);
        if(t==null)t=facetSearch.search(query,global.facetManager());
        return new Facets(t.all.count,t.facets(),global.yearWidth()>0?t:null);
    }
    private Facets searchFacets(Query filter,D q,boolean requested)throws IOException{
        if(global.yearWidth()>0&&(q.n("yearFrom")>0||q.n("yearTo")>0)){
            int from=positive(q,"yearFrom",1),to=positive(q,"yearTo",Integer.MAX_VALUE);
            Query base=query(q.with("yearFrom",0,"yearTo",0));
            // For a narrow year range, prefer the Lucene range index to a full scan.
            boolean broad=global.all.between(from,to,1)*2>=global.all.count;
            Facets shared=searchFacets(base,requested&&(broad||base instanceof MatchAllDocsQuery));
            if(shared!=null){
                var selected=shared.breakdown().slice(from,to);
                return new Facets(selected.all.count,requested?selected.facets():null,null);
            }
        }
        return searchFacets(filter,requested);
    }
    private Facets searchFacets(Query query,boolean requested)throws IOException{
        var task=requested?facets.computeIfAbsent(query,k->new FutureTask<>(()->collectFacets(k))):facets.get(query);
        if(!requested&&(task==null||!task.isDone()))return null;
        task.run(); // One collector per concurrent identical query, outside the LRU lock.
        try{return task.get();}
        catch(InterruptedException e){Thread.currentThread().interrupt();throw new IOException(e);}
        catch(ExecutionException e){facets.remove(query,task);throw new IOException(e.getCause());}
    }
    List<String> tokens(String text)throws IOException{
        var parts=new LinkedHashSet<String>();
        try(var stream=analyzer.tokenStream("title",text)){
            var term=stream.addAttribute(CharTermAttribute.class);
            stream.reset();
            while(stream.incrementToken())parts.add(term.toString());
            stream.end();
        }
        return new ArrayList<>(parts);
    }
    static Query exact(String field,String token){return new TermQuery(new Term(field,token));}
    static Query words(String token){
        return new DisjunctionMaxQuery(List.of(new BoostQuery(exact("title",token),4),
            new BoostQuery(exact("author",token),2),exact("body",token),exact("tags",token)),.1f);
    }
    static void filter(BooleanQuery.Builder b,String field,List<String> ids){
        if(!ids.isEmpty())b.add(new TermInSetQuery(field,ids.stream().map(BytesRef::new).toList()),FILTER);
    }
    Query query(D q)throws IOException{
        if(q.s("dataScope").equals("SIMULATED")
                ||!q.ids("authorIds").isEmpty()||!q.ids("coauthorIds").isEmpty())return new MatchNoDocsQuery();
        var b=new BooleanQuery.Builder();
        var types=q.ids("types");
        if(!types.isEmpty()){
            // Old snapshots have only papers and no kind postings. Skip a redundant
            // filter whenever all of the current snapshot's types were requested.
            long selected=0;
            for(var bucket:global.types)if(types.contains(bucket.id))selected+=bucket.count;
            if(selected==0)return new MatchNoDocsQuery();
            if(selected<global.all.count)filter(b,"kind",types);
        }
        String text=q.s("q").strip();
        if(text.matches("(?i)A-[a-f0-9-]{36}"))b.add(exact("id",text),MUST);
        else if(!text.isBlank()){
            List<String> parts=tokens(text);
            if(parts.isEmpty())return new MatchNoDocsQuery();
            if(parts.size()>64)throw ApiError.of(40001,"Use at most 64 search terms.");
            for(String token:parts)b.add(words(token),MUST);
        }
        if(!q.s("authorName").isBlank()){
            List<String> names=tokens(q.s("authorName"));
            if(names.isEmpty())return new MatchNoDocsQuery();
            for(String name:names)b.add(exact("author",name),MUST);
        }
        if(q.n("yearFrom")>0||q.n("yearTo")>0)
            b.add(IntPoint.newRangeQuery("year",positive(q,"yearFrom",1),positive(q,"yearTo",Integer.MAX_VALUE)),FILTER);
        filter(b,"field",q.ids("fieldIds"));filter(b,"institution",q.ids("institutionIds"));filter(b,"source",q.ids("sources"));
        for(String k:List.of("fieldBucket","fieldId"))if(!q.s(k).isBlank())b.add(exact("field",q.s(k)),FILTER);
        var built=b.build();
        return built.clauses().isEmpty()?new MatchAllDocsQuery():built;
    }
    D get(StoredFields fields,int doc)throws IOException{
        String value=fields.document(doc).get("record");
        return read(value.getBytes(StandardCharsets.UTF_8));
    }
    D find(String id)throws IOException{
        var hits=searcher.search(exact("id",id),1);
        if(hits.scoreDocs.length==0)throw ApiError.missing();
        return get(reader.storedFields(),hits.scoreDocs[0].doc);
    }
    D search(D q)throws IOException{
        int page=positive(q,"page",1),size=positive(q,"pageSize",20);
        if((long)page*size>10000)throw ApiError.of(40001,"Narrow the results before paging beyond 10,000.");
        var filter=query(q);
        Sort sort=switch(q.s("sort")){
            case "year_desc"->new Sort(new SortField("year",SortField.Type.INT,true));
            case "updated_desc"->new Sort(new SortField("updated",SortField.Type.STRING,true));
            case "citations_desc"->new Sort(new SortField("citations",SortField.Type.LONG,true));
            default->null;
        };
        var hits=sort==null?searcher.search(filter,page*size):searcher.search(filter,page*size,sort);
        var items=new ArrayList<D>();
        var fields=reader.storedFields();
        for(int i=(page-1)*size;i<hits.scoreDocs.length;i++)items.add(Records.summary(get(fields,hits.scoreDocs[i].doc)));
        boolean include=q.b("includeFacets");
        var result=searchFacets(filter,q,include);
        long count=result!=null?result.count():hits.totalHits.relation==TotalHits.Relation.EQUAL_TO?
            hits.totalHits.value:searcher.count(filter);
        return d("list",items,"page",page,"pageSize",size,"total",count,
            "dataUpdatedAt",stamp.s("asOf"),"facets",include?result.groups():null);
    }
    D related(D origin,int limit)throws IOException{
        var b=new BooleanQuery.Builder();
        for(String word:tokens(origin.s("title")).stream().filter(s->s.length()>2&&!Set.of("the","and","for","with","from").contains(s)).limit(15).toList())
            b.add(exact("title",word),SHOULD);
        b.add(exact("id",origin.s("achievementId")),MUST_NOT);
        var records=new ArrayList<D>();
        var fields=reader.storedFields();
        for(var hit:searcher.search(b.build(),50).scoreDocs)records.add(get(fields,hit.doc));
        return Recommendations.related(origin,records,Set.of(),limit);
    }
    D suggest(D q)throws IOException{
        var terms=tokens(q.s("q"));
        if(terms.isEmpty()||terms.size()>12||q.s("kind").equals("AUTHOR"))return d("suggestions",List.of());
        var b=new BooleanQuery.Builder();
        String last=terms.remove(terms.size()-1);
        for(String t:terms)b.add(exact("title",t),MUST);
        if(last.length()<2&&terms.isEmpty())return d("suggestions",List.of());
        b.add(new PrefixQuery(new Term("title",last),new MultiTermQuery.TopTermsScoringBooleanQueryRewrite(32)),MUST);
        var results=new ArrayList<D>();
        var fields=reader.storedFields();
        for(var hit:searcher.search(b.build(),positive(q,"limit",6)).scoreDocs){
            D r=get(fields,hit.doc);String title=r.s("title");
            if(title.length()<=200&&tokens(title).size()<=64)results.add(d("text",title,"resourceId",r.s("achievementId"),"kind","TITLE"));
        }
        return d("suggestions",results);
    }
    static D page(List<D> items,D q){
        int p=positive(q,"page",1),n=positive(q,"pageSize",20);
        return d("list",items.stream().skip((p-1L)*n).limit(n).toList(),"total",items.size(),"page",p,"pageSize",n);
    }
    D window(Totals t,int lo,int hi){
        return d("yearFrom",lo,"yearTo",hi,"achievementCount",t.all.count,"paperCount",t.types[0].count,
            "sources",new TreeSet<>(t.source.map.keySet()),"classificationVersions",List.of("as published"),"ruleVersions",List.of("snapshot"));
    }
    D changes(D q)throws IOException{
        int end=positive(q,"yearTo",Integer.parseInt(stamp.s("asOf").substring(0,4)));
        int start=positive(q,"yearFrom",end-2);
        int prevEnd=positive(q,"previousYearTo",start-1),prevStart=positive(q,"previousYearFrom",prevEnd-(end-start));
        if(start>end||prevStart>prevEnd)throw ApiError.of(40002,"Invalid comparison years.");
        var previous=aggregate(query(q.with("yearFrom",prevStart,"yearTo",prevEnd,"q",q.s("keyword"))));
        var current=aggregate(query(q.with("yearFrom",start,"yearTo",end,"q",q.s("keyword"))));
        var ids=new TreeSet<>(previous.field.map.keySet());ids.addAll(current.field.map.keySet());
        var rows=new ArrayList<D>();
        boolean comparable=end-start==prevEnd-prevStart&&prevEnd==start-1;
        for(String id:ids){
            var before=previous.field.map.get(id);var after=current.field.map.get(id);
            long n=before==null?0:before.count,m=after==null?0:after.count;
            rows.add(d("fieldId",id,"name",after==null?before.name:after.name,"previousCount",n,"currentCount",m,
                "previousShare",n/(double)Math.max(1,previous.all.count),"currentShare",m/(double)Math.max(1,current.all.count),
                "delta",m-n,"growthPercent",n>0&&comparable?100.0*(m-n)/n:null,"comparison",!comparable?"WINDOW_MISMATCH":n==0?"NO_BASELINE":"OK"));
        }
        rows.sort(Comparator.<D>comparingLong(r->-r.n("currentCount")));
        return stamp.with("comparison",comparable?"OK":"WINDOW_MISMATCH","previousWindow",window(previous,prevStart,prevEnd),
             "currentWindow",window(current,start,end),"fields",rows,"topics",List.of(),"cooccurrences",List.of());
    }
    D run(String op,D p,D q)throws IOException{
        return switch(op){
            case "searchAchievements"->search(q);
            case "getAchievement"->find(p.s("achievementId"));
            case "listRelatedAchievements"->related(find(p.s("achievementId")),positive(q,"limit",5));
            case "suggestSearch"->suggest(q);
            case "listFields"->d("list",global.field.sorted().stream().map(v->d("fieldId",v.id,"name",v.name,"children",List.of())).toList());
            case "listInstitutions"->global.institution.directory(q);
            case "getStatsDashboard","getStatsOverview"->new D(aggregate(query(q)).dashboard(q)).with("asOf",stamp.s("asOf"),
                "dataVersion",stamp.s("dataVersion"),"dataScope","REAL","stale",false,"classificationVersion","as published","algorithmVersion","Lucene 9");
            case "getFieldStats","getInstitutionStats"->{
                Totals t=aggregate(query(q.with("q","")));
                yield (op.equals("getFieldStats")?t.field:t.institution).ranking(q.s("q"),positive(q,"page",1),positive(q,"pageSize",20));
            }
            case "getHotTopics"->changes(q);
            case "listScholars"->page(List.of(),q);
            default->throw ApiError.missing();
        };
    }
    Response handle(Request req)throws IOException{
        if(!Set.of("GET","HEAD").contains(req.method()))return Response.json(405,d("code",40501,"msg","Read-only archive"));
        String path=req.path();
        if(path.equals("/healthz"))return Response.json(200,d("status","UP","records",reader.numDocs(),"authors",0,"readOnly",true,
            "scope","FULL","asOf",stamp.s("asOf"),"dataVersion",stamp.s("dataVersion"),
            "import",d("time",stamp.s("asOf"),"total",reader.numDocs())));
        if(path.equals("/")||path.equals("/index.html")||path.startsWith("/assets/")||path.equals("/reference/app.css")||path.equals("/reference/prototype.css"))return web.run(req);
        if(!path.startsWith("/api/v1/")||path.startsWith("/api/v1/admin/"))return Response.json(404,d("code",40401));
        try{
            if(path.startsWith("/api/v1/discovery/")){
                String value=DiscoveryViews.validate(path,parameters(req.query()));
                var key=new PublicQueries.Key("discovery",path,value);
                var data=responses.get(key,()->path.equals(DiscoveryViews.TIMELINE)
                    ?DiscoveryViews.timeline(this,facetSearch,value):DiscoveryViews.galaxy(this,value));
                return Response.json(200,d("code",0,"data",data,"msg","success","traceId",id("tr_")));
            }
            var m=contract.match("GET",path);var r=m.route();
            if(r.bearer()&&!r.optional())throw ApiError.missing();
            D q=contract.query(r,parameters(req.query()));
            var key=new PublicQueries.Key(r.op(),path,stringify(q));
            var data=responses.get(key,()->run(r.op(),m.p(),q));
            return Response.json(200,d("code",0,"data",data,"msg","success","traceId",id("tr_")));
        }catch(ApiError e){return Response.json(e.status(),d("code",e.code,"msg",e.getMessage())).add(e.headers);}
    }
    public static void main(String[] args)throws Exception{
        Archive live=open(Path.of(args[0]),args[1]);
        var server=PortableMain.listener(live.settings,16);
        server.createContext("/",ex->{
            try{
                var uri=ex.getRequestURI();Response result;
                try{result=uri.toString().length()>3000?Response.json(414,d()):live.handle(new Request(ex.getRequestMethod(),uri.getPath(),uri.getRawQuery(),Map.of(),new byte[0],""));}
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
    }
}
