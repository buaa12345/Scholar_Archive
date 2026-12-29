package asap;

import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import static asap.Json.*;

public interface Index {
    record Projection(String id,long version,boolean withdrawn){}
    record Mutation(String id,long version,D record){}
    void upsert(D record);
    void withdraw(String id,long version);
    Map<String,Projection> versions(List<String> ids);
    List<Projection> after(String cursor,int limit);
    Set<String> apply(List<Mutation> writes);
    D search(D q,Discovery filter);
    static Index open(Settings s,Store store){return s.css().isBlank()?new Local(store):new Css(s,store);}
    final class Local implements Index{
        final Store store;
        Local(Store store){this(store,Math.min(64L*1024*1024,Runtime.getRuntime().maxMemory()/24));}
        @Override public void upsert(D record){
            store.tx(()->{
                D old=store.find("searchIndex",record.s("achievementId"));
                if(old==null||old.n("version")<=record.n("version"))
                    store.save("searchIndex",record.s("achievementId"),Records.summary(record).with("version",record.n("version"),
                        "abstractText",record.s("abstractText"),"isSimulated",Governance.simulated(record)));
                return null;
            });
        }
        @Override public void withdraw(String id,long version){
            store.tx(()->{
                D old=store.find("searchIndex",id);
                if(old!=null&&old.n("version")<=version)store.save("searchIndex",id,d("achievementId",id,"version",version,"isWithdrawn",true));
                return null;
            });
        }
        @Override public Set<String> apply(List<Mutation> writes){
            return store.tx(()->{
                var applied=new HashSet<String>();
                for(Mutation write:writes){
                    if(write.record()==null)withdraw(write.id(),write.version());
                    else upsert(write.record());
                    applied.add(write.id());
                }
                return applied;
            });
        }
        private Projection projection(String id,D row){return new Projection(id,row.n("version"),row.b("isWithdrawn"));}
        @Override public Map<String,Projection> versions(List<String> ids){
            return store.readSnapshot(()->{
                var found=new HashMap<String,Projection>();
                store.findMany("searchIndex",ids).forEach((id,row)->found.put(id,projection(id,row)));
                return found;
            });
        }
        @Override public List<Projection> after(String cursor,int limit){return store.after("searchIndex",cursor,limit).stream()
            .map(e->projection(e.id(),e.value())).toList();}
        private record Snapshot(String revision,List<D> rows){}
        private volatile Snapshot snapshot;
        private final long cacheBudget;
        Local(Store store,long budget){this.store=store;this.cacheBudget=budget;}

        // Read the MySQL cursor once. If the snapshot outgrows its budget, continue
        // the same query without retaining the catalog. No per-row re-serialization.
        private void visit(String revision,java.util.function.Consumer<D> visitor){
            if(!(store instanceof Store.Sql sql)){
                store.all("searchIndex").forEach(visitor);
                return;
            }
            Snapshot current=snapshot;
            if(current==null||!current.revision.equals(revision)){
                synchronized(this){
                    current=snapshot;
                    if(current==null||!current.revision.equals(revision)){
                        class Loader implements java.util.function.ObjIntConsumer<D>{
                            long remaining=cacheBudget;
                            List<D> rows=new ArrayList<>();
                            public void accept(D row,int bytes){
                                if(row.b("isWithdrawn"))return;
                                if(rows!=null){
                                    remaining-=Math.max(512,bytes);
                                    if(remaining<0)rows=null;
                                    else rows.add(row);
                                }
                                visitor.accept(row);
                            }
                        }
                        Loader loader=new Loader();
                        sql.visit("searchIndex",loader);
                        snapshot=new Snapshot(revision,loader.rows);
                        return;
                    }
                }
            }
            if(current.rows==null)sql.visit("searchIndex",(row,bytes)->visitor.accept(row));
            else current.rows.forEach(visitor);
        }
        @Override public D search(D q,Discovery logic){
            return store.readSnapshot(()->{
                D marker=Optional.ofNullable(store.find("meta","index")).orElseGet(Json::d);
                String revision=marker.s("revision","legacy:"+marker.s("updated"));
                return logic.localPage(visitor->visit(revision,visitor),q).with("dataUpdatedAt",marker.get("updated"));
            });
        }
    }
    final class Css implements Index{
        private final Settings settings;
        private final Store store;
        private final HttpClient client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).followRedirects(HttpClient.Redirect.NEVER).build();
        Css(Settings s){this(s,null);}
        Css(Settings s,Store store){
            settings=s;this.store=store;
            URI url=URI.create(s.css());if(url.getHost()==null||url.getUserInfo()!=null||!Set.of("http","https").contains(url.getScheme()))throw new IllegalArgumentException("Invalid CSS endpoint");
            if(!s.cssIndex().matches("[a-z][a-z0-9._-]{2,70}"))throw new IllegalArgumentException("Invalid CSS index");
        }
        private void markUpdated(){
            if(store==null)return;
            try{store.tx(()->{store.save("meta","index",d("updated",time()));return null;});}catch(RuntimeException ignored){}
        }
        String lastUpdatedAt(){
            if(store==null)return null;
            try{D m=store.find("meta","index");return m==null?null:m.s("updated",null);}catch(RuntimeException e){return null;}
        }
        private HttpResponse<byte[]> request(String method,String path,Object data){
            return request(method,path,data==null?null:Json.bytes(data),"application/json");
        }
        private HttpResponse<byte[]> request(String method,String path,byte[] data,String contentType){
            try{
                var b=HttpRequest.newBuilder(URI.create(settings.css().replaceAll("/+$","")+path)).timeout(Duration.ofSeconds(8))
                    .header("Accept","application/json");
                if(!settings.cssUser().isBlank())b.header("Authorization","Basic "+Base64.getEncoder().encodeToString(
                    (settings.cssUser()+":"+settings.cssPassword()).getBytes(StandardCharsets.UTF_8)));
                if(data!=null)b.header("Content-Type",contentType);
                return client.send(b.method(method,data==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofByteArray(data)).build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            }catch(Exception e){throw ApiError.unavailable();}
        }
        private String indexPath(){return "/"+settings.cssIndex();}
        public void initialize(){
            int status=request("HEAD",indexPath(),null).statusCode();if(status==200)return;
            if(status!=404)throw ApiError.unavailable();
            D props=d("achievementId",d("type","keyword"),"type",d("type","keyword"),"year",d("type","integer"),
                "title",d("type","text"),"abstractText",d("type","text"),"updatedAt",d("type","keyword"),"citationCount",d("type","integer"),
                "authorIds",d("type","keyword"),"fieldIds",d("type","keyword"),"institutionIds",d("type","keyword"),"authorNames",d("type","text"),
                "paperKeywords",d("type","text","fields",d("keyword",d("type","keyword"))),
                "sourceAuthority",d("type","float"),"completeness",d("type","float"),
                "isSimulated",d("type","boolean"),"isWithdrawn",d("type","boolean"));
            var r=request("PUT",indexPath(),d("mappings",d("properties",props)));
            if(r.statusCode()>=300&&request("HEAD",indexPath(),null).statusCode()!=200)throw ApiError.unavailable();
        }
        @Override public void upsert(D record){
            write(record.s("achievementId"),record.n("version"),publicDoc(record));
        }
        static double sourceAuthority(D record){
            if(Governance.simulated(record))return 0.50;
            String name=lower(record.o("source").s("name"));
            if(name.contains("openalex")||name.contains("dblp"))return 1.0;
            if(name.contains("authorized")||name.contains("patent")||name.contains("project")||name.contains("award")||name.contains("nsfc"))return 0.85;
            if(name.contains("researcher"))return 0.75;
            return 0.60;
        }
        static double completeness(D record){
            int filled=0,total=8;
            if(!record.s("title").isBlank())filled++;
            if(!record.s("abstractText").isBlank())filled++;
            if(Records.year(record)>0)filled++;
            if(!record.rows("authors").isEmpty())filled++;
            if(!record.rows("institutions").isEmpty())filled++;
            if(!record.rows("fields").isEmpty())filled++;
            if(!record.o("source").s("recordUrl").isBlank())filled++;
            String subtype=record.s("type").toLowerCase(Locale.ROOT);
            if(!record.o(subtype).isEmpty())filled++;
            return filled/(double)total;
        }
        static D publicDoc(D record){
            return Records.summary(record).with("abstractText",record.s("abstractText"),"authorIds",record.rows("authors").stream().map(a->a.s("scholarId")).filter(s->!s.isBlank()).toList(),
                "authorNames",record.rows("authors").stream().map(a->a.s("name")).toList(),
                "fieldIds",record.rows("fields").stream().map(a->a.s("fieldId")).toList(),
                "institutionIds",record.rows("institutions").stream().map(a->a.s("institutionId")).toList(),
                "paperKeywords",Analytics.keywords(record),"sourceAuthority",sourceAuthority(record),
                "completeness",completeness(record),"isSimulated",Governance.simulated(record));
        }
        Analytics.Counts summary(){
            D body=d("size",0,"track_total_hits",true,
                "query",d("bool",d("must_not",List.of(d("term",d("isWithdrawn",true))))),
                "aggs",d("types",d("terms",d("field","type","size",4),
                    "aggs",d("years",d("terms",d("field","year","missing",0,"size",1102),
                        "aggs",d("citations",d("sum",d("field","citationCount"))))))));
            var response=request("POST",indexPath()+"/_search",body);
            if(response.statusCode()!=200)throw ApiError.unavailable();
            return parseSummary(Json.read(response.body()));
        }
        static Analytics.Counts parseSummary(D reply){
            D types=reply.o("aggregations").o("types");
            if(reply.b("timed_out")||reply.o("_shards").n("failed")>0||types.n("sum_other_doc_count")>0||
                !types.containsKey("buckets"))throw ApiError.unavailable();
            var counts=new Analytics.Counts();
            for(D type:types.rows("buckets")){
                D years=type.o("years");
                if(!Records.TYPES.contains(type.s("key"))||years.n("sum_other_doc_count")>0)throw ApiError.unavailable();
                for(D bucket:years.rows("buckets"))
                    counts.add(type.s("key"),bucket.n("key"),bucket.n("doc_count"),bucket.o("citations").n("value"));
            }
            D total=reply.o("hits").o("total");
            if(!total.s("relation").equals("eq")||total.n("value")!=counts.count)throw ApiError.unavailable();
            return counts;
        }
        List<String> relatedCandidates(D origin){
            var matching=new ArrayList<D>();
            String content=clean(origin.s("title")+" "+String.join(" ",Analytics.keywords(origin)),300);
            if(!content.isBlank())matching.add(d("multi_match",d("query",content,"fields",List.of("title^4","abstractText","paperKeywords^2"))));
            var keys=Analytics.keywords(origin);
            if(!keys.isEmpty())matching.add(d("terms",d("paperKeywords.keyword",keys,"boost",3)));
            var authors=Analytics.authors(origin);
            if(!authors.isEmpty())matching.add(d("terms",d("authorIds",authors,"boost",2)));
            var fields=origin.rows("fields").stream().map(row->row.s("fieldId")).filter(id->!id.isBlank()).distinct().toList();
            if(!fields.isEmpty())matching.add(d("terms",d("fieldIds",fields)));
            if(matching.isEmpty())return List.of();
            var exclude=List.of(d("term",d("achievementId",origin.s("achievementId"))),d("term",d("isWithdrawn",true)));
            var body=d("size",100,"_source",false,"track_total_hits",false,"query",d("bool",d("should",matching,"minimum_should_match",1,"must_not",exclude)),
                "sort",List.of(d("_score","desc"),d("achievementId","asc")));
            return searchResponse(body).o("hits").rows("hits").stream().map(row->row.s("_id")).toList();
        }
        @Override public void withdraw(String id,long version){
            write(id,version,d("achievementId",id,"isWithdrawn",true));
        }
        private void write(String id,long version,D doc){
            if(!id.matches("[A-Za-z0-9_-]+"))throw ApiError.field("achievementId","Invalid ID.");
            int result=request("PUT",indexPath()+"/_doc/"+id+"?version_type=external_gte&version="+Math.max(1,version)+"&refresh=wait_for",doc).statusCode();
            if(result!=200&&result!=201&&result!=409)throw ApiError.unavailable();
            markUpdated();
        }
        @Override public Set<String> apply(List<Mutation> writes){
            var body=new StringBuilder();
            for(Mutation mutation:writes){
                if(!mutation.id().matches("[A-Za-z0-9_-]+"))continue;
                D action=d("index",d("_id",mutation.id(),"version",Math.max(1,mutation.version()),"version_type","external_gte"));
                D doc=mutation.record()==null?d("achievementId",mutation.id(),"isWithdrawn",true):publicDoc(mutation.record());
                body.append(Json.stringify(action)).append('\n').append(Json.stringify(doc)).append('\n');
            }
            if(body.isEmpty())return Set.of();
            var response=request("POST",indexPath()+"/_bulk?refresh=wait_for",body.toString().getBytes(StandardCharsets.UTF_8),"application/x-ndjson");
            if(response.statusCode()!=200)throw ApiError.unavailable();
            var applied=new HashSet<String>();
            for(D item:Json.read(response.body()).rows("items")){
                D result=item.o("index");long status=result.n("status");
                if(status==200||status==201||status==409)applied.add(result.s("_id"));
            }
            if(!applied.isEmpty())markUpdated();
            return applied;
        }
        private Projection projection(D row){return new Projection(row.s("_id"),row.n("_version"),row.o("_source").b("isWithdrawn"));}
        @Override public Map<String,Projection> versions(List<String> ids){
            var response=request("POST",indexPath()+"/_mget?_source_includes=isWithdrawn",d("ids",ids));
            if(response.statusCode()!=200)throw ApiError.unavailable();
            var result=new HashMap<String,Projection>();
            for(D doc:Json.read(response.body()).rows("docs")){
                if(doc.containsKey("error"))throw ApiError.unavailable();
                if(doc.b("found"))result.put(doc.s("_id"),projection(doc));
            }
            return result;
        }
        @Override public List<Projection> after(String cursor,int limit){
            D query=d("size",limit,"sort",List.of(d("achievementId","asc")),"version",true,"_source",List.of("isWithdrawn"));
            if(!cursor.isBlank())query.put("search_after",List.of(cursor));
            var response=request("POST",indexPath()+"/_search",query);
            if(response.statusCode()!=200)throw ApiError.unavailable();
            return Json.read(response.body()).o("hits").rows("hits").stream().map(this::projection).toList();
        }
        private D searchResponse(D body){
            var response=request("POST",indexPath()+"/_search",body);
            if(response.statusCode()!=200)throw ApiError.unavailable();
            D envelope=Json.read(response.body());
            if(envelope.b("timed_out")||envelope.o("_shards").n("failed")>0)throw ApiError.unavailable();
            return envelope;
        }
        List<D> suggestions(String text){
            return search(d("q",text,"sort","relevance","pageSize",50,"includeFacets",false),null,true).rows("list");
        }
        @Override public D search(D q,Discovery logic){return search(q,logic,false);}
        private D search(D q,Discovery logic,boolean suggest){
            long p=q.n("page")>0?q.n("page"):1,s=q.n("pageSize")>0?q.n("pageSize"):20;
            if(p>10000/s)throw ApiError.field("page","The CSS result window is limited to 10,000 records.");
            List<D> filter=new ArrayList<>(),must=new ArrayList<>();
            for(var pair:Map.of("types","type","fieldIds","fieldIds","institutionIds","institutionIds","authorIds","authorIds","sources","source.name.keyword").entrySet()){
                List<String> ids=q.ids(pair.getKey());if(!ids.isEmpty())filter.add(d("terms",d(pair.getValue(),ids)));
            }
            if(!q.s("fieldBucket").isBlank())filter.add(d("term",d("fieldIds",q.s("fieldBucket"))));
            for(var id:q.ids("coauthorIds"))filter.add(d("term",d("authorIds",Records.scholarId(id))));
            var range=d();if(q.n("yearFrom")>0)range.put("gte",q.n("yearFrom"));if(q.n("yearTo")>0)range.put("lte",q.n("yearTo"));
            if(!range.isEmpty())filter.add(d("range",d("year",range)));
            if(!q.s("q").isBlank())must.add(d("multi_match",d("query",q.s("q"),"fields",List.of("title^3","paperKeywords^2","authorNames","abstractText"))));
            if(!q.s("authorName").isBlank())must.add(d("match",d("authorNames",q.s("authorName"))));
            String sortKey=q.s("sort");
            boolean hasTextQuery=!must.isEmpty();
            String sort=switch(sortKey){case "year_desc"->"year";case "citations_desc"->"citationCount";case "updated_desc"->"updatedAt";default->hasTextQuery?"_score":"updatedAt";};
            var omit=new ArrayList<D>();omit.add(d("term",d("isWithdrawn",true)));
            if(q.s("dataScope").equals("SIMULATED"))filter.add(d("term",d("isSimulated",true)));
            if(q.s("dataScope").equals("REAL"))omit.add(d("term",d("isSimulated",true)));
            D boolQuery=d("bool",d("filter",filter,"must",must,"must_not",omit));
            D finalQuery=rankingQuery(boolQuery,hasTextQuery,sortKey,java.time.Year.now().getValue());
            D body=d("from",(p-1)*s,"size",s,"track_total_hits",!suggest,"query",finalQuery,
                "_source",suggest?List.of("achievementId","title","authors"):Results.SUMMARY,
                "sort",List.of(d(sort,"desc"),d("achievementId","asc")));
            boolean facets=!Boolean.FALSE.equals(q.get("includeFacets"));
            if(facets)body.put("aggs",d("types",terms("type"),"years",terms("year"),"fields",terms("fieldIds"),"institutions",terms("institutionIds"),
                "authors",terms("authorIds"),"sources",terms("source.name.keyword")));
            D envelope=searchResponse(body),h=envelope.o("hits");
            var list=h.rows("hits").stream().map(x->x.o("_source")).map(Results::withoutIndexFields).toList();
            if(suggest)return d("list",list);
            D meta=facets?logic.searchMetadata(envelope.o("aggregations")):d("facets",null,"dataUpdatedAt",lastUpdatedAt());
            return meta.with("list",list,"total",h.get("total") instanceof Number n?n.longValue():h.o("total").n("value"),"page",p,"pageSize",s);
        }
        /**
         * SPEC-SEARCH-004 weighted ranking via ES/CSS function_score:
         * 0.45 * BM25 + 0.20 * log1p(citationCount) + 0.15 * yearDecay + 0.10 * sourceAuthority + 0.10 * completeness
         */
        static D rankingQuery(D boolQuery,boolean hasTextQuery,String sortKey,int currentYear){
            if(!hasTextQuery||Set.of("year_desc","citations_desc","updated_desc").contains(sortKey))return boolQuery;
            D weightedBool=d("bool",boolQuery.o("bool").with("boost",0.45));
            List<D> functions=List.of(
                d("field_value_factor",d("field","citationCount","modifier","log1p","missing",0),"weight",0.20),
                d("gauss",d("year",d("origin",currentYear,"scale",5,"decay",0.5)),"weight",0.15),
                d("field_value_factor",d("field","sourceAuthority","missing",0.5),"weight",0.10),
                d("field_value_factor",d("field","completeness","missing",0.5),"weight",0.10)
            );
            return d("function_score",d("query",weightedBool,"functions",functions,"score_mode","sum","boost_mode","sum"));
        }
        private D terms(String key){return d("terms",d("field",key,"size",100));}
    }
    final class Results{
        static final List<String> SUMMARY=List.of("achievementId","type","title","year","authors","institutions","fields","source","updatedAt","citationCount","isSimulated");
        static D withoutIndexFields(D x){return x.select(SUMMARY.toArray(String[]::new));}
    }
}
