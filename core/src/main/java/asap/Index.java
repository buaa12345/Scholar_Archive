package asap;

import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import static asap.Json.*;

public interface Index {
    void upsert(D record);
    D search(D q,Discovery filter);
    static Index open(Settings s,Store store){return s.css().isBlank()?new Local(store):new Css(s);}
    final class Local implements Index{
        final Store store;
        Local(Store store){this.store=store;}
        @Override public void upsert(D record){
            store.tx(()->{
                D old=store.find("searchIndex",record.s("achievementId"));
                if(old==null||old.n("version")<=record.n("version"))
                    store.save("searchIndex",record.s("achievementId"),Records.summary(record).with("version",record.n("version")));
                store.save("meta","index",d("updated",time()));return null;
            });
        }
        @Override public D search(D q,Discovery logic){
            List<D> hits=logic.match(store.all("searchIndex").stream().map(r->{var v=new D(r);v.remove("version");return v;}).toList(),q,true);
            D updated=store.find("meta","index");
            return Records.page(hits,q).with("facets",!Boolean.FALSE.equals(q.get("includeFacets"))?logic.facets(hits):null,
                "dataUpdatedAt",updated==null?null:updated.s("updated"));
        }
    }
    final class Css implements Index{
        private final Settings settings;
        private final HttpClient client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).followRedirects(HttpClient.Redirect.NEVER).build();
        Css(Settings s){
            settings=s;
            URI url=URI.create(s.css());if(url.getHost()==null||url.getUserInfo()!=null||!Set.of("http","https").contains(url.getScheme()))throw new IllegalArgumentException("Invalid CSS endpoint");
            if(!s.cssIndex().matches("[a-z][a-z0-9._-]{2,70}"))throw new IllegalArgumentException("Invalid CSS index");
        }
        private HttpResponse<byte[]> request(String method,String path,Object data){
            try{
                var b=HttpRequest.newBuilder(URI.create(settings.css().replaceAll("/+$","")+path)).timeout(Duration.ofSeconds(8))
                    .header("Accept","application/json");
                if(!settings.cssUser().isBlank())b.header("Authorization","Basic "+Base64.getEncoder().encodeToString(
                    (settings.cssUser()+":"+settings.cssPassword()).getBytes(StandardCharsets.UTF_8)));
                if(data!=null)b.header("Content-Type","application/json");
                return client.send(b.method(method,data==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofByteArray(Json.bytes(data))).build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            }catch(Exception e){throw ApiError.unavailable();}
        }
        private String indexPath(){return "/"+settings.cssIndex();}
        public void initialize(){
            int status=request("HEAD",indexPath(),null).statusCode();if(status==200)return;
            if(status!=404)throw ApiError.unavailable();
            D props=d("achievementId",d("type","keyword"),"type",d("type","keyword"),"year",d("type","integer"),
                "title",d("type","text"),"abstractText",d("type","text"),"updatedAt",d("type","keyword"),"citationCount",d("type","integer"),
                "authorIds",d("type","keyword"),"fieldIds",d("type","keyword"),"institutionIds",d("type","keyword"),"authorNames",d("type","text"));
            var r=request("PUT",indexPath(),d("mappings",d("properties",props)));
            if(r.statusCode()>=300&&request("HEAD",indexPath(),null).statusCode()!=200)throw ApiError.unavailable();
        }
        @Override public void upsert(D record){
            String id=record.s("achievementId");
            if(!id.matches("[A-Za-z0-9_-]+"))throw ApiError.field("achievementId","Invalid ID.");
            D publicDoc=Records.summary(record).with("abstractText",record.s("abstractText"),"authorIds",record.rows("authors").stream().map(a->a.s("scholarId")).filter(s->!s.isBlank()).toList(),
                "authorNames",record.rows("authors").stream().map(a->a.s("name")).toList(),
                "fieldIds",record.rows("fields").stream().map(a->a.s("fieldId")).toList(),
                "institutionIds",record.rows("institutions").stream().map(a->a.s("institutionId")).toList());
            int result=request("PUT",indexPath()+"/_doc/"+id+"?version_type=external_gte&version="+record.n("version")+"&refresh=wait_for",publicDoc).statusCode();
            if(result!=200&&result!=201&&result!=409)throw ApiError.unavailable();
        }
        @Override public D search(D q,Discovery logic){
            long p=q.n("page")>0?q.n("page"):1,s=q.n("pageSize")>0?q.n("pageSize"):20;
            if((p-1)*s+s>10000)throw ApiError.field("page","The CSS result window is limited to 10,000 records.");
            List<D> filter=new ArrayList<>(),must=new ArrayList<>();
            for(var pair:Map.of("types","type","fieldIds","fieldIds","institutionIds","institutionIds","authorIds","authorIds").entrySet()){
                List<String> ids=q.ids(pair.getKey());if(!ids.isEmpty())filter.add(d("terms",d(pair.getValue(),ids)));
            }
            var range=d();if(q.n("yearFrom")>0)range.put("gte",q.n("yearFrom"));if(q.n("yearTo")>0)range.put("lte",q.n("yearTo"));
            if(!range.isEmpty())filter.add(d("range",d("year",range)));
            if(!q.s("q").isBlank())must.add(d("multi_match",d("query",q.s("q"),"fields",List.of("title^3","authorNames","abstractText"))));
            if(!q.s("authorName").isBlank())must.add(d("match",d("authorNames",q.s("authorName"))));
            String sort=switch(q.s("sort")){case "year_desc"->"year";case "citations_desc"->"citationCount";case "updated_desc"->"updatedAt";default->must.isEmpty()?"updatedAt":"_score";};
            D body=d("from",(p-1)*s,"size",s,"track_total_hits",true,"query",d("bool",d("filter",filter,"must",must)),
                "sort",List.of(d(sort,"desc"),d("achievementId","asc")));
            boolean facets=!Boolean.FALSE.equals(q.get("includeFacets"));
            if(facets)body.put("aggs",d("types",terms("type"),"years",terms("year"),"fields",terms("fieldIds"),"institutions",terms("institutionIds")));
            var r=request("POST",indexPath()+"/_search",body);if(r.statusCode()!=200)throw ApiError.unavailable();
            D envelope=Json.read(r.body()),h=envelope.o("hits");
            var list=h.rows("hits").stream().map(x->x.o("_source")).map(Results::withoutIndexFields).toList();
            D resultFacets=null;if(facets){resultFacets=d();for(var k:List.of("types","years","fields","institutions"))
                resultFacets.put(k,envelope.o("aggregations").o(k).rows("buckets").stream().map(b->d("key",b.s("key"),"label",logic.facetLabel(k,b.s("key")),"count",b.n("doc_count"))).toList());}
            return d("list",list,"total",h.get("total") instanceof Number n?n.longValue():h.o("total").n("value"),"page",p,"pageSize",s,
                "facets",resultFacets,"dataUpdatedAt",null);
        }
        private D terms(String key){return d("terms",d("field",key,"size",100));}
    }
    final class Results{
        static D withoutIndexFields(D x){var c=new D(x);for(String key:List.of("authorIds","authorNames","fieldIds","institutionIds","abstractText"))c.remove(key);return c;}
    }
}
