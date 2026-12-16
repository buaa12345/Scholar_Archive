package asap;

import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;
import static asap.Json.*;
import static asap.Wire.Result.*;

public final class Discovery {
    final Store store;
    final Records records;
    final Index index;
    static final Map<String,String> LABELS=Map.of("I001","Example University","I002","Open Research Institute",
        "F08","Engineering and Information Science","F0812","Computer Science and Technology","F0830","Environmental Science and Engineering");
    public Discovery(Store store,Records records,Index index){this.store=store;this.records=records;this.index=index;}
    public static List<D> limit(List<D> list,long n){return list.subList(0,(int)Math.min(list.size(),Math.max(0,n)));}
    static String join(Collection<String> s){return String.join(" ",s);}
    static boolean any(List<String> wanted,List<D> refs,String key){return wanted.isEmpty()||refs.stream().anyMatch(o->wanted.contains(o.s(key)));}
    Set<String> expanded(List<String> fields){
        var out=new LinkedHashSet<>(fields);
        for(int i=0;i<12;i++){int n=out.size();for(D f:store.all("fields"))if(out.contains(f.s("parentId")))out.add(f.s("fieldId"));if(n==out.size())break;}
        return out;
    }
    List<D> match(List<D> rows,D q,boolean search){
        List<String> types=q.ids("types"), inst=q.ids("institutionIds"), authors=q.ids("authorIds").stream().map(Records::scholarId).toList(),
            fields=new ArrayList<>(expanded(q.ids("fieldIds")));
        String words=lower(q.s("q"));
        long y0=q.n("yearFrom"),y1=q.n("yearTo");
        Comparator<D> order=switch(q.s("sort",search?"updated_desc":"year_desc")){
            case "year_desc"->Comparator.<D>comparingLong(Records::year).reversed();
            case "citations_desc"->Comparator.<D>comparingLong(a->a.containsKey("citationCount")?a.n("citationCount"):a.o("paper").n("citationCount")).reversed();
            case "relevance"->Comparator.<D>comparingInt(a->includes(a.s("title"),words)?1:0).reversed();
            default->Comparator.<D,String>comparing(a->a.s("updatedAt")).reversed();
        };
        return rows.stream().filter(x->types.isEmpty()||types.contains(x.s("type"))).filter(x->y0==0||Records.year(x)>=y0)
            .filter(x->y1==0||(Records.year(x)>0&&Records.year(x)<=y1))
            .filter(x->any(fields,x.rows("fields"),"fieldId")&&any(inst,x.rows("institutions"),"institutionId")&&any(authors,x.rows("authors"),"scholarId"))
            .filter(x->q.s("authorName").isBlank()||x.rows("authors").stream().anyMatch(a->includes(a.s("name"),q.s("authorName"))))
            .filter(x->{
                if(words.isBlank())return true;
                String corpus=lower(x.s("title")+" "+x.s("abstractText")+" "+join(x.rows("authors").stream().map(a->a.s("name")).toList()));
                return Arrays.stream(words.split("\\s+")).allMatch(corpus::contains);
            }).sorted(order.thenComparing(x->x.s("achievementId"))).toList();
    }
    String facetLabel(String key,String id){
        if(key.equals("fields")||key.equals("institutions")){
            var map=store.find(key,id);return map==null?id:map.s("name",id);
        }return id;
    }
    List<D> buckets(List<D> list,Function<D,List<String>> values,String kind){
        var counts=new HashMap<String,Long>();
        for(D row:list)for(String key:new HashSet<>(values.apply(row)))if(key!=null&&!key.isBlank())counts.merge(key,1L,Long::sum);
        return counts.entrySet().stream().sorted(Map.Entry.<String,Long>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()))
            .map(e->d("key",e.getKey(),"label",facetLabel(kind,e.getKey()),"count",e.getValue())).toList();
    }
    D facets(List<D> list){
        return d("types",buckets(list,r->List.of(r.s("type")),"types"),"years",buckets(list,r->List.of(r.s("year")),"years"),
            "fields",buckets(list,r->r.rows("fields").stream().map(f->f.s("fieldId")).toList(),"fields"),
            "institutions",buckets(list,r->r.rows("institutions").stream().map(f->f.s("institutionId")).toList(),"institutions"));
    }
    private D scholarSummary(D s){
        String orcid="";if(s.b("orcidPublic"))orcid=s.s("orcid").replaceFirst("^https://orcid\\.org/","");
        return s.select("scholarId","name","title").with("orcid",orcid.isEmpty()?null:orcid,
            "institutions",records.refs("institutions","institutionId",s.get("institutionIds")),
            "fields",records.refs("fields","fieldId",s.get("fieldIds")));
    }
    private D directory(D q){
        String word=lower(q.s("q"));String urlFree=word.replaceFirst("^https?://orcid\\.org/","").replace("-","");
        var found=store.all("scholars").stream().filter(Records::visible).map(this::scholarSummary).filter(s->{
            if(word.isBlank())return true;
            if(!s.s("orcid").isBlank()&&lower(s.s("orcid")).replace("-","").equals(urlFree))return true;
            String scope=lower(s.s("name")+" "+s.s("title")+" "+join(s.rows("fields").stream().map(f->f.s("name")+" "+LABELS.getOrDefault(f.s("fieldId"),"")).toList())
                +" "+join(s.rows("institutions").stream().map(i->i.s("name")+" "+LABELS.getOrDefault(i.s("institutionId"),"")).toList()));
            return Arrays.stream(word.split("\\s+")).allMatch(scope::contains);
        }).sorted(Comparator.comparing(s->s.s("name"))).map(s->{D p=records.portal(s.s("scholarId"));
            return s.with("bindingStatus",p==null?"NO_PORTAL":p.s("bindingStatus"));
        }).toList();
        return Records.page(found,q);
    }
    private List<D> authored(String scholar){return records.published().stream().filter(x->x.rows("authors").stream().anyMatch(a->a.s("scholarId").equals(scholar))).toList();}
    private D scholarPage(D s,Auth.Actor actor){
        String sid=s.s("scholarId");D portal=records.portal(sid);
        var authors=authored(sid);D counts=d("total",authors.size());
        for(String type:Records.TYPE_ORDER)counts.put(type,authors.stream().filter(r->r.s("type").equals(type)).count());
        D viewer=null;
        if(actor!=null){
            String active=store.all("claims").stream().filter(c->c.s("scholarId").equals(sid)&&c.s("accountId").equals(actor.id())&&
                Set.of("SUBMITTED","PENDING_REVIEW","RETURNED","APPEALING").contains(c.s("status"))).map(c->c.s("claimId")).findFirst().orElse(null);
            boolean claimed=portal!=null&&portal.s("bindingStatus").equals("CLAIMED"),mine=claimed&&portal.s("accountId").equals(actor.id());
            viewer=d("canClaim",actor.role().equals("SCHOLAR")&&!claimed&&active==null,"canManage",mine,"activeClaimId",active);
        }
        return scholarSummary(s).with("portal",portal==null?null:portal.select("portalId","bindingStatus"),
            "achievementCounts",counts,"viewerContext",viewer,"updatedAt",s.s("updatedAt"));
    }
    private List<D> fields(String parent,boolean children,int depth){
        return store.all("fields").stream().filter(f->f.s("parentId").equals(parent))
            .map(f->f.with("children",children&&depth<12?fields(f.s("fieldId"),true,depth+1):List.of())).toList();
    }
    private static long citations(List<D> docs){return docs.stream().mapToLong(x->x.o("paper").n("citationCount")).sum();}
    private D snapshot(D payload){return payload.with("scope","Published public records","asOf",time(),"dataVersion",Json.signature(payload).substring(0,16));}
    private D network(D q,List<D> docs) {
        String sid=Records.scholarId(q.s("scholarId")),field=q.s("fieldId");
        if(sid.isBlank()&&field.isBlank())throw ApiError.field("scholarId","Provide a scholar or field.");
        if(!sid.isBlank())records.scholar(sid);
        var edges=new LinkedHashMap<String,D>();var nodes=new LinkedHashMap<String,Long>();
        for(D r:docs){
            if(!field.isBlank()&&!any(List.of(field),r.rows("fields"),"fieldId"))continue;
            List<String> group=r.rows("authors").stream().map(x->x.s("scholarId")).filter(x->Records.visible(store.find("scholars",x))).distinct().sorted().toList();
            if(!sid.isBlank()&&!group.contains(sid))continue;
            for(int i=0;i<group.size();i++){
                var a=group.get(i);nodes.merge(a,1L,Long::sum);
                for(int j=i+1;j<group.size();j++){
                    String b=group.get(j),id=a+":"+b;D old=edges.get(id);
                    edges.put(id,d("sourceScholarId",a,"targetScholarId",b,"weight",old==null?1:old.n("weight")+1));
                }
            }
        }
        int max=(int)(q.n("limit")>0?q.n("limit"):200);
        List<String> selection=nodes.keySet().stream().limit(max).toList();
        var ids=new HashSet<>(selection);
        return d("nodes",selection.stream().map(k->{D s=records.scholar(k);var inst=records.refs("institutions","institutionId",s.get("institutionIds"));
            return d("scholarId",k,"name",s.s("name"),"institutionName",inst.isEmpty()?null:inst.get(0).s("name"),"weight",nodes.get(k));}).toList(),
            "edges",edges.values().stream().filter(e->ids.contains(e.s("sourceScholarId"))&&ids.contains(e.s("targetScholarId"))).toList(),
            "asOf",time(),"truncated",nodes.size()>max);
    }
    Wire.Result run(Wire.Call c){
        D q=c.q;
        return switch(c.op){
            case "searchAchievements"->ok(index.search(q.with("fieldIds",new ArrayList<>(expanded(q.ids("fieldIds"))),
                "authorIds",q.ids("authorIds").stream().map(Records::scholarId).toList()),this));
            case "getAchievement"->ok(Records.detail(records.achievement(c.p.s("achievementId"))));
            case "listRelatedAchievements"->{
                D first=records.achievement(c.p.s("achievementId"));
                var ids=first.rows("fields").stream().map(f->f.s("fieldId")).toList();
                var hits=records.published().stream().filter(r->!r.s("achievementId").equals(first.s("achievementId"))&&any(ids,r.rows("fields"),"fieldId")).map(Records::summary).toList();
                yield ok(d("items",limit(hits,q.n("limit")>0?q.n("limit"):5)));
            }
            case "suggestSearch"->{
                var hits=new LinkedHashMap<String,D>();String text=q.s("q"),kind=q.s("kind");
                for(D rec:records.published()){
                    if(!kind.equals("AUTHOR")&&includes(rec.s("title"),text))hits.put(rec.s("achievementId"),d("text",rec.s("title"),"kind","TITLE","resourceId",rec.s("achievementId")));
                    if(!kind.equals("TITLE"))for(D a:rec.rows("authors"))if(includes(a.s("name"),text))
                        hits.put(a.s("name")+a.s("scholarId"),d("text",a.s("name"),"kind","AUTHOR","resourceId",a.get("scholarId")));
                }yield ok(d("suggestions",limit(new ArrayList<>(hits.values()),q.n("limit")>0?q.n("limit"):10)));
            }
            case "listScholars"->ok(directory(q));
            case "getScholarPortal"->ok(scholarPage(records.scholar(c.p.s("scholarId")),c.actor));
            case "listScholarAchievements"->ok(Records.page(match(authored(records.scholar(c.p.s("scholarId")).s("scholarId")),q,false).stream().map(Records::summary).toList(),q));
            case "listFields"->ok(d("list",fields(q.s("parentId"),q.b("includeChildren"),0)));
            case "listInstitutions"->ok(Records.page(store.all("institutions").stream().filter(i->includes(i.s("name")+" "+LABELS.getOrDefault(i.s("institutionId"),""),q.s("q"))).toList(),q));
            case "getStatsOverview"->{
                var l=match(records.published(),q,false);
                yield ok(snapshot(d("achievementCount",l.size(),"scholarCount",l.stream().flatMap(r->r.rows("authors").stream()).map(a->a.s("scholarId")).filter(x->!x.isBlank()).distinct().count(),
                    "institutionCount",l.stream().flatMap(r->r.rows("institutions").stream()).map(a->a.s("institutionId")).distinct().count(),
                    "paperCitationCount",citations(l),"byType",Records.TYPE_ORDER.stream().map(t->d("type",t,"count",l.stream().filter(x->x.s("type").equals(t)).count())).toList())));
            }
            case "getFieldStats"->{
                var l=match(records.published(),q,false);var bs=buckets(l,x->x.rows("fields").stream().map(y->y.s("fieldId")).toList(),"fields");
                var result=bs.stream().map(b->d("fieldId",b.s("key"),"name",b.s("label"),"achievementCount",b.n("count"),"trend",
                    buckets(l.stream().filter(r->any(List.of(b.s("key")),r.rows("fields"),"fieldId")).toList(),r->List.of(r.s("year")),"years")
                        .stream().map(k->d("year",Integer.parseInt(k.s("key")),"count",k.n("count"))).toList())).toList();
                yield ok(snapshot(Records.page(result,q)));
            }
            case "getInstitutionStats"->{
                var l=match(records.published(),q,false);var bs=buckets(l,x->x.rows("institutions").stream().map(y->y.s("institutionId")).toList(),"institutions");
                var result=new ArrayList<D>();for(D b:bs){String id=b.s("key");result.add(d("institutionId",id,"name",b.s("label"),"rank",result.size()+1,"achievementCount",b.n("count"),
                    "paperCitationCount",citations(l.stream().filter(r->any(List.of(id),r.rows("institutions"),"institutionId")).toList())));}
                yield ok(snapshot(Records.page(result,q)));
            }
            case "getHotTopics"->{
                D filter=q.s("fieldId").isBlank()?q:q.with("fieldIds",List.of(q.s("fieldId")));
                var l=match(records.published(),filter,false);var bs=buckets(l,x->{var k=x.o("paper").ids("keywords");return k.isEmpty()?Arrays.stream(lower(x.s("title")).split("\\W+")).filter(w->w.length()>3).limit(4).toList():k;},"topics");
                yield ok(snapshot(d("keywords",limit(bs,q.n("limit")>0?q.n("limit"):20).stream().map(z->d("text",z.s("label"),"count",z.n("count"),"weight",z.n("count")/(double)Math.max(1,l.size()))).toList())));
            }
            case "getCoauthorNetwork"->ok(network(q,records.published()));
            default->throw ApiError.missing();
        };
    }
}
