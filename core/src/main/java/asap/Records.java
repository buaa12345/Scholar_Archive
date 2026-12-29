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
    D portal(String id){return store.portalFor(scholarId(id));}
    D achievement(String id){D r=store.find("achievements",id);if(!visible(r))throw ApiError.missing();return r;}
    List<D> published(){return store.all("achievements").stream().filter(Records::visible).toList();}
    static boolean hasAuthor(D record,String scholar){
        return record.rows("authors").stream().anyMatch(a->scholarId(a.s("scholarId")).equals(scholar));
    }
    List<D> authored(String scholar){
        var aliases=List.of("S-LIN","S-HU","S-CHEN").stream().filter(id->scholarId(id).equals(scholar)).toList();
        return store.possibleAuthorRecords(scholar,aliases).stream().filter(Records::visible).filter(record->hasAuthor(record,scholar)).toList();
    }
    D ownedPortal(String account,String scholar){
        scholar(scholar);
        D portal=portal(scholar);
        if(portal==null||!portal.s("accountId").equals(account)||!portal.s("bindingStatus").equals("CLAIMED"))throw ApiError.denied();
        return portal;
    }
    void seed(){
        if(!settings.seed())return;
        store.tx(()->{
            boolean initialized=store.find("meta","seed-catalog")!=null;
            if(initialized&&store.find("meta","seed-source-formats")!=null)return null;
            var path=settings.contract().resolveSibling("fixtures.json");
            try{
                byte[] raw;
                if(Files.exists(path))raw=Files.readAllBytes(path);
                else try(var stream=Records.class.getResourceAsStream("/contract/fixtures.json")){
                    if(stream==null)throw new IllegalStateException("Missing known course fixtures");
                    raw=stream.readAllBytes();
                }
                D f=Json.read(raw);
                if(initialized){
                    for(D source:f.rows("sources")){
                        String id=source.s("sourceId");
                        if(id.endsWith("-FILE")&&store.find("sources",id)==null)store.save("sources",id,source);
                    }
                    store.save("meta","seed-source-formats",d("at",time()));
                    return null;
                }
                for(var k:Map.of("scholars","scholarId","institutions","institutionId","fields","fieldId","portals","portalId",
                    "sources","sourceId","achievements","achievementId").entrySet())
                    for(D doc:f.rows(k.getKey()))store.save(k.getKey(),doc.s(k.getValue()),doc);
                for(D row:f.rows("achievements"))if(visible(row)){
                    store.save("searchIndex",row.s("achievementId"),summary(row).with("abstractText",row.s("abstractText"),
                        "version",row.n("version"),"isSimulated",Governance.simulated(row)));
                    if(!settings.css().isBlank()){
                        String event=row.s("achievementId")+":"+row.n("version");
                        store.save("indexEvents",event,d("eventId",event,"achievementId",row.s("achievementId"),
                            "version",row.n("version"),"createdAt",time()));
                    }
                }
                store.save("meta","seed-catalog",d("at",time()));
                store.save("meta","seed-source-formats",d("at",time()));
                store.save("meta","index",d("updated",time()));
            }catch(java.io.IOException e){throw new IllegalStateException("Cannot load course fixtures",e);}
            return null;
        });
    }
    void initializeClassification(){
        ReferenceData.install(store);
        if(store.find("meta","analyticsLegacyClassification")!=null)return;
        store.tx(()->{
            if(store.find("meta","analyticsLegacyClassification")==null)
                store.save("meta","analyticsLegacyClassification",d("version",store.taxonomy()));
            return null;
        });
    }
    static D summary(D row){
        return row.select("achievementId","type","title","year","authors","institutions","fields","source","updatedAt","isSimulated")
            .with("citationCount",row.s("type").equals("PAPER")?row.o("paper").get("citationCount"):null);
    }
    static D detail(D row){
        D v=new D(row);v.keySet().removeIf(k->k.startsWith("_")||k.equals("visibility"));return v.with("isSimulated",Governance.simulated(row));
    }
    static long year(D x){return x.n("year")>0?x.n("year"):x.o("paper").n("publicationYear");}
    List<D> refs(String lookup,String key,Object supplied){
        return refs(key,supplied,id->store.find(lookup,id));
    }
    static List<D> refs(String key,Object supplied,java.util.function.Function<String,D> resolve){
        var list=new ArrayList<D>();
        for(Object x:Json.list(supplied)){
            String id=x instanceof String s?s:obj(x).s(key);
            if(id.isBlank())continue;
            D from=resolve.apply(id);
            if(from!=null&&list.stream().noneMatch(a->a.s(key).equals(id)))list.add(from.select(key,"name"));
        }return list;
    }
    public record Published(D record,boolean changed){}
    // A review may change the public link, but attribution and collection time come from the source.
    static D reviewPatch(D content,String kind){
        D patch=content.select("title","year","abstractText","authors","fields","institutions",lower(kind));
        D source=content.o("source");
        if(source.containsKey("recordUrl")){
            String url=source.s("recordUrl").strip();
            if(!url.isBlank()&&https(url)==null)throw ApiError.field("source.recordUrl","Use an HTTPS address for the public source.");
            patch.put("source",d("recordUrl",url.isBlank()?null:url));
        }
        if(patch.isEmpty())throw ApiError.of(40002,"Supply a supported metadata change.");
        return patch;
    }
    // Resolve the submitted fields before merging, so an old top-level year cannot mask a correction.
    static D paperYearPatch(D patch){
        return paperYearPatch(patch,null);
    }
    static D paperYearPatch(D patch,D before){
        D paper=patch.o("paper");
        Object top=patch.get("year"),nested=paper.get("publicationYear");
        if(top==null&&nested==null){
            if(before!=null&&year(before)>0&&(patch.containsKey("year")||paper.containsKey("publicationYear")))
                throw ApiError.of(40002,"Enter the corrected publication year. An existing year cannot be cleared.");
            return patch;
        }
        long year=top!=null?patch.n("year"):paper.n("publicationYear");
        if(year<1000||year>2100||!sameYear(top,year)||!sameYear(nested,year))
            throw ApiError.of(40002,"Use the same whole year from 1000 to 2100 for the record and publication.");
        return patch.with("year",year,"paper",paper.with("publicationYear",year));
    }
    private static boolean sameYear(Object value,long year){
        return value==null||value instanceof Number n&&n.doubleValue()==year;
    }
    static long publicationYear(D row,D typed){
        long year=year(row);
        if(year>0)return year;
        String stamp=typed.s("awardDate",typed.s("startDate",typed.s("applicationDate","")));
        return stamp.matches("\\d{4}.*")?Long.parseLong(stamp.substring(0,4)):year;
    }
    // Only an explicit correction can select an existing ID. Weak matches require a review
    // tied to the same candidate versions when the asynchronous publisher runs.
    String reviewMatches(D row,String target){
        String strong=Governance.strong(row);
        var possible=new TreeMap<String,Long>();
        for(D other:store.publicationCandidates(row)){
            if(other.s("achievementId").equals(target))continue;
            String found=Governance.strong(other);
            if(!strong.isBlank()&&!found.isBlank()){
                if(strong.equals(found))throw ApiError.conflict("This identifier is already registered. Request a correction instead.");
                continue;
            }
            if(target==null&&year(other)==year(row)&&lower(other.s("title")).equals(lower(row.s("title")))){
                if(!visible(other))throw ApiError.conflict("This record requires catalog review before publication.");
                possible.put(other.s("achievementId"),other.n("version"));
            }
        }
        return possible.isEmpty()?"":signature(possible);
    }
    Published publishReviewed(D input,String target,String actor,String reviewedMatches) {
        return publish(input,target,actor,reviewedMatches,false);
    }
    Published publishGoverned(D input,String target,String actor) {
        return publish(input,target,actor,"",true);
    }
    private Published publish(D patch,String target,String actor,String reviewedMatches,boolean governed) {
        return store.tx(()->{
            D before=target==null?null:achievement(target);
            String kind=patch.s("type",before==null?"":before.s("type"));if(!TYPES.contains(kind))throw ApiError.of(40002,"Record type is invalid.");
            if(before!=null&&!kind.equals(before.s("type")))throw ApiError.of(40002,"Record type cannot change.");
            D input=kind.equals("PAPER")?paperYearPatch(patch,before):patch;
            D merged=before==null?new D(input):before.with();merged.putAll(input);
            String title=clean(merged.s("title"),700);if(title.isBlank())throw ApiError.of(40002,"A title is required.");
            String subtype=kind.toLowerCase(Locale.ROOT);D typed=merged.o(subtype);
            if(before!=null&&input.containsKey(subtype)){
                typed=new D(before.o(subtype));
                typed.putAll(input.o(subtype));
            }
            if(typed.isEmpty())throw ApiError.of(40002,"Type-specific record fields are required.");
            var authors=new ArrayList<D>();int seq=1;
            for(var a:Json.list(merged.get("authors"))){
                D item=a instanceof String s?d("name",s):obj(a);
                String sid=scholarId(item.s("scholarId"));D known=store.find("scholars",sid);
                String name=clean(item.s("name",visible(known)?known.s("name"):""),150);
                if(name.isBlank())continue;
                String role=item.s("contributorRole",switch(kind){
                    case "PATENT"->"INVENTOR";
                    case "PROJECT"->"PROJECT_MEMBER";
                    case "AWARD"->"AWARD_RECIPIENT";
                    default->"AUTHOR";
                });
                authors.add(d("scholarId",visible(known)?sid:null,"name",name,"order",seq,"authorOrder",seq,
                    "contributorRole",role,"correspondingAuthor",kind.equals("PAPER")&&item.b("correspondingAuthor")));
                seq++;
            }
            long year=publicationYear(merged,typed);
            if(year!=0&&(year<1000||year>2100))throw ApiError.of(40002,"Invalid publication year.");
            if(authors.isEmpty())throw ApiError.of(40002,"At least one author is required.");
            String doi=lower(typed.s("doi")).replaceFirst("^https?://(dx\\.)?doi\\.org/","");
            String natural=!doi.isBlank()?"doi:"+doi:kind+":"+lower(typed.s("patentNumber",typed.s("projectNumber","")));
            if(natural.endsWith(":"))natural=kind+":"+lower(title)+"|"+year+"|"+lower(authors.get(0).s("name"));
            String dedup=sha(natural);
            String key=before==null?id("A-"):before.s("achievementId");
            D src=before!=null&&!governed?mergePatch(before.o("source"),input.o("source").select("recordUrl")):merged.o("source");
            D cleanedSource=d("name",clean(src.s("name","Researcher submission"),100),
                "recordUrl",https(src.s("recordUrl")),"collectedAt",src.s("collectedAt",time()));
            Object inst=merged.containsKey("institutionIds")?merged.get("institutionIds"):merged.get("institutions");
            Object fld=merged.containsKey("fieldIds")?merged.get("fieldIds"):merged.get("fields");
            D result=d("achievementId",key,"type",kind,"title",title,"year",year==0?null:year,
                "abstractText",clean(merged.s("abstractText"),10000),"authors",authors,"institutions",refs("institutions","institutionId",inst),
                "fields",refs("fields","fieldId",fld),subtype,typed,"source",cleanedSource,"visibility","PUBLIC","_dedup",dedup,
                "version",before==null?1:before.n("version")+1,"updatedAt",time());
            if(governed||before!=null&&before.containsKey("isSimulated"))result.put("isSimulated",merged.b("isSimulated"));
            if(!governed&&!reviewMatches(result,target).equals(reviewedMatches))
                throw ApiError.conflict("The matching records changed. Resubmit for duplicate review.");
            if(before!=null&&before.containsKey("_overrides"))result.put("_overrides",before.get("_overrides"));
            if(merged.containsKey("datePrecision"))result.put("datePrecision",merged.get("datePrecision"));
            var stableKeys=new String[]{"type","title","year","abstractText","authors","institutions","fields",subtype};
            boolean changed=before==null||!signature(before.select(stableKeys)).equals(signature(result.select(stableKeys)))||
                input.containsKey("source")&&!Objects.equals(before.o("source").select("name","recordUrl"),cleanedSource.select("name","recordUrl"))||
                !Objects.equals(before.get("datePrecision"),result.get("datePrecision"));
            if(changed){
                for(String keyName:List.of("_analyticsSourceId","_analyticsSourceRule"))
                    if(merged.containsKey(keyName))result.put(keyName,merged.get(keyName));
                if(before!=null&&before.rows("fields").equals(result.rows("fields"))){
                    if(before.containsKey("_classificationVersion"))result.put("_classificationVersion",before.get("_classificationVersion"));
                }else{
                    result.put("_classificationVersion",store.taxonomy());
                }
                store.save("achievements",key,result);
                if(!governed)new Governance(store,this).recordPublished(result);
                String update=id("U");
                store.save("updates",update,d("updateId",update,"achievementId",key,"version",result.n("version"),"operatorId",actor,"createdAt",time()));
                String event=key+":"+result.n("version");
                store.save("indexEvents",event,d("eventId",event,"achievementId",key,"version",result.n("version"),"createdAt",time()));
            }
            return new Published(changed?result:before,changed);
        });
    }
    static D mergePatch(D prior,D patch){
        D merged=new D(prior);
        patch.forEach((key,value)->merged.put(key,value instanceof Map<?,?>?mergePatch(prior.o(key),obj(value)):value));
        return merged;
    }
    void protectReview(String id,D changed){
        D current=store.require("achievements",id);
        D applied=d();
        changed.forEach((key,val)->{
            if(current.containsKey(key))applied.put(key,val instanceof Map<?,?>?current.o(key).select(obj(val).keySet().toArray(String[]::new)):current.get(key));
        });
        if(current.s("type").equals("PAPER")&&(changed.containsKey("year")||changed.o("paper").containsKey("publicationYear"))){
            applied.put("year",current.get("year"));
            applied.put("paper",applied.o("paper").with("publicationYear",current.get("year")));
        }
        store.save("achievements",id,current.with("_overrides",mergePatch(current.o("_overrides"),applied)));
    }
    static D page(List<?> rows,D q){
        long size=q.containsKey("pageSize")?q.n("pageSize"):20,page=q.containsKey("page")?q.n("page"):1;
        long start=Math.max(0,Math.min(rows.size(),(page-1)*size));
        int end=(int)Math.min(rows.size(),start+size);
        return d("list",rows.subList((int)start,end),"total",rows.size(),"page",page,"pageSize",size);
    }
    static String mask(String email){int at=email.indexOf('@');return at<1?"":email.substring(0,1)+"***"+email.substring(at);}
    static void notify(Store store,String account,String type,String title,String claimId){
        notify(store,account,type,title,claimId,null);
    }
    static void notify(Store store,String account,String type,String title,String claimId,String changeApplicationId){
        String key=id("N");D notification=d("notificationId",key,"accountId",account,"type",type,"title",title,
            "claimId",claimId,"read",false,"createdAt",time());
        if(changeApplicationId!=null)notification.put("changeApplicationId",changeApplicationId);
        store.save("notifications",key,notification);
    }
}
