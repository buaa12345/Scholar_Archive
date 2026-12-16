package asap;

import java.nio.file.Files;
import java.util.*;
import static asap.Json.*;

public final class Records {
    public static final Set<String> TYPES=Set.of("PAPER","PATENT","PROJECT","AWARD");
    public static final List<String> TYPE_ORDER=List.of("PAPER","PATENT","PROJECT","AWARD");
    final Store store;
    final Settings settings;
    static final String LIN="S-bf812486-f4b0-42f3-a900-a5282910b1ca";
    static final String HU="S-0f32453b-ae05-45a5-8a47-7fd607eb98e1";
    static final String CHEN="S-ec980ff6-d248-41d4-9b37-46643468d12b";
    Records(Store store,Settings settings){this.store=store;this.settings=settings;}
    static String scholarId(String key){return switch(key){case "S-LIN"->LIN;case "S-HU"->HU;case "S-CHEN"->CHEN;default->key;};}
    static boolean visible(D x){return x!=null&&!Boolean.FALSE.equals(x.get("isPublic"))&&x.s("visibility","PUBLIC").equals("PUBLIC");}
    D scholar(String id){D s=store.find("scholars",scholarId(id));if(!visible(s))throw ApiError.missing();return s;}
    D portal(String id){return store.all("portals").stream().filter(x->x.s("scholarId").equals(scholarId(id))).findFirst().orElse(null);}
    D achievement(String id){D r=store.find("achievements",id);if(!visible(r))throw ApiError.missing();return r;}
    List<D> published(){return store.all("achievements").stream().filter(Records::visible).toList();}
    void seed(){
        if(!settings.seed())return;
        store.tx(()->{
            if(store.find("meta","seed-catalog")!=null)return null;
            var path=settings.contract().resolveSibling("fixtures.json");
            try{
                byte[] raw;
                if(Files.exists(path))raw=Files.readAllBytes(path);
                else try(var stream=Records.class.getResourceAsStream("/contract/fixtures.json")){
                    if(stream==null)throw new IllegalStateException("Missing known course fixtures");
                    raw=stream.readAllBytes();
                }
                D f=Json.read(raw);
                for(var k:Map.of("scholars","scholarId","institutions","institutionId","fields","fieldId","portals","portalId",
                    "sources","sourceId","achievements","achievementId").entrySet())
                    for(D doc:f.rows(k.getKey()))store.save(k.getKey(),doc.s(k.getValue()),doc);
                for(D row:f.rows("achievements"))if(visible(row)){
                    store.save("searchIndex",row.s("achievementId"),summary(row));
                    if(!settings.css().isBlank()){
                        String event=row.s("achievementId")+":"+row.n("version");
                        store.save("indexEvents",event,d("eventId",event,"achievementId",row.s("achievementId"),
                            "version",row.n("version"),"createdAt",time()));
                    }
                }
                store.save("meta","seed-catalog",d("at",time()));
                store.save("meta","index",d("updated",time()));
            }catch(java.io.IOException e){throw new IllegalStateException("Cannot load course fixtures",e);}
            return null;
        });
    }
    static D summary(D row){
        return row.select("achievementId","type","title","year","authors","institutions","fields","source","updatedAt")
            .with("citationCount",row.s("type").equals("PAPER")?row.o("paper").get("citationCount"):null);
    }
    static D detail(D row){D v=new D(row);v.remove("visibility");v.remove("_dedup");return v;}
    static long year(D x){return x.n("year")>0?x.n("year"):x.o("paper").n("publicationYear");}
    List<D> refs(String lookup,String key,Object supplied){
        var list=new ArrayList<D>();
        for(Object x:Json.list(supplied)){
            String id=x instanceof String s?s:obj(x).s(key);
            if(id.isBlank())continue;
            D from=store.find(lookup,id);
            if(from!=null&&list.stream().noneMatch(a->a.s(key).equals(id)))list.add(from.select(key,"name"));
        }return list;
    }
    public record Published(D record,boolean changed){}
    Published publish(D input,String target,String actor,String sourceId,String externalId) {
        return store.tx(()->{
            D before=target==null?null:achievement(target);
            String kind=input.s("type",before==null?"":before.s("type"));if(!TYPES.contains(kind))throw ApiError.of(40002,"Record type is invalid.");
            if(before!=null&&!kind.equals(before.s("type")))throw ApiError.of(40002,"Record type cannot change.");
            D merged=before==null?new D(input):before.with();merged.putAll(input);
            String title=clean(merged.s("title"),700);if(title.isBlank())throw ApiError.of(40002,"A title is required.");
            String subtype=kind.toLowerCase(Locale.ROOT);D typed=merged.o(subtype);
            if(typed.isEmpty())throw ApiError.of(40002,"Type-specific record fields are required.");
            var authors=new ArrayList<D>();int seq=1;
            for(var a:Json.list(merged.get("authors"))){
                D item=a instanceof String s?d("name",s):obj(a);
                String sid=scholarId(item.s("scholarId"));D known=store.find("scholars",sid);
                String name=clean(item.s("name",visible(known)?known.s("name"):""),150);
                if(name.isBlank())continue;
                authors.add(d("scholarId",visible(known)?sid:null,"name",name,"order",seq++));
            }
            long year=year(merged);
            if(year<=0){
                String stamp=typed.s("awardDate",typed.s("startDate",typed.s("applicationDate","")));
                if(stamp.matches("\\d{4}.*"))year=Long.parseLong(stamp.substring(0,4));
            }
            if(year!=0&&(year<1000||year>2100))throw ApiError.of(40002,"Invalid publication year.");
            if(authors.isEmpty())throw ApiError.of(40002,"At least one author is required.");
            String doi=lower(typed.s("doi")).replaceFirst("^https?://(dx\\.)?doi\\.org/","");
            String natural=!doi.isBlank()?"doi:"+doi:kind+":"+lower(typed.s("patentNumber",typed.s("projectNumber","")));
            if(natural.endsWith(":"))natural=kind+":"+lower(title)+"|"+year+"|"+lower(authors.get(0).s("name"));
            String dedup=sha(natural);
            D existing=before;
            if(existing==null&&sourceId!=null&&!externalId.isBlank()){
                D mark=store.find("sourceIdentity",sha(sourceId+"|"+externalId));
                if(mark!=null)existing=store.find("achievements",mark.s("achievementId"));
            }
            if(existing==null){
                final String key=dedup;
                existing=store.all("achievements").stream().filter(r->r.s("_dedup").equals(key)||
                    r.s("type").equals(kind)&&lower(r.s("title")).equals(lower(title))&&year(r)==year(merged)).findFirst().orElse(null);
            }
            if(existing!=null&&!visible(existing))throw ApiError.conflict("An unpublished record cannot be restored by harvesting or a normal change.");
            if(existing!=null&&!existing.s("type").equals(kind))throw ApiError.conflict("A source record cannot change its achievement type.");
            String key=existing==null?id("A-"):existing.s("achievementId");
            D src=merged.o("source");D cleanedSource=d("name",clean(src.s("name","Researcher submission"),100),
                "recordUrl",https(src.s("recordUrl")),"collectedAt",src.s("collectedAt",time()));
            Object inst=merged.containsKey("institutionIds")?merged.get("institutionIds"):merged.get("institutions");
            Object fld=merged.containsKey("fieldIds")?merged.get("fieldIds"):merged.get("fields");
            D result=d("achievementId",key,"type",kind,"title",title,"year",year==0?null:year,
                "abstractText",clean(merged.s("abstractText"),10000),"authors",authors,"institutions",refs("institutions","institutionId",inst),
                "fields",refs("fields","fieldId",fld),subtype,typed,"source",cleanedSource,"visibility","PUBLIC","_dedup",dedup,
                "version",existing==null?1:existing.n("version")+1,"updatedAt",time());
            var stableKeys=new String[]{"type","title","year","abstractText","authors","institutions","fields",subtype};
            boolean changed=existing==null||!signature(existing.select(stableKeys)).equals(signature(result.select(stableKeys)));
            if(changed){
                store.save("achievements",key,result);
                String update=id("U");
                store.save("updates",update,d("updateId",update,"achievementId",key,"version",result.n("version"),"operatorId",actor,"createdAt",time()));
                String event=key+":"+result.n("version");
                store.save("indexEvents",event,d("eventId",event,"achievementId",key,"version",result.n("version"),"createdAt",time()));
            }
            if(sourceId!=null&&!externalId.isBlank())store.save("sourceIdentity",sha(sourceId+"|"+externalId),d("achievementId",key));
            return new Published(changed?result:existing,changed);
        });
    }
    static D page(List<?> rows,D q){
        long size=q.containsKey("pageSize")?q.n("pageSize"):20,page=q.containsKey("page")?q.n("page"):1;
        long start=Math.max(0,Math.min(rows.size(),(page-1)*size));
        int end=(int)Math.min(rows.size(),start+size);
        return d("list",rows.subList((int)start,end),"total",rows.size(),"page",page,"pageSize",size);
    }
    static String mask(String email){int at=email.indexOf('@');return at<1?"":email.substring(0,1)+"***"+email.substring(at);}
    static void notify(Store store,String account,String type,String title,String claimId){
        String key=id("N");store.save("notifications",key,d("notificationId",key,"accountId",account,"type",type,"title",title,
            "claimId",claimId,"read",false,"createdAt",time()));
    }
}
