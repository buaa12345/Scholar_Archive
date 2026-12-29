package asap;

import java.util.*;
import java.util.function.Function;
import static asap.Json.*;
import static asap.Wire.Result.*;

public final class Discovery {
    final Store store;
    final Records records;
    final Index index;
    final Analytics analytics;
    static final Map<String,String> LABELS=Map.of("I001","Example University","I002","Open Research Institute",
        "F08","Engineering and Information Science","F0812","Computer Science and Technology","F0830","Environmental Science and Engineering");
    public Discovery(Store store,Records records,Index index){
        this.store=store;this.records=records;this.index=index;this.analytics=new Analytics(this);
    }
    public static List<D> limit(List<D> list,long n){return list.subList(0,(int)Math.min(list.size(),Math.max(0,n)));}
    static String join(Collection<String> s){return String.join(" ",s);}
    static boolean any(List<String> wanted,List<D> refs,String key){return wanted.isEmpty()||refs.stream().anyMatch(o->wanted.contains(o.s(key)));}
    Set<String> expanded(List<String> fields){
        return expanded(fields,fields.isEmpty()?List.of():store.all("fields"));
    }
    static Set<String> expanded(List<String> fields,Collection<D> definitions){
        var out=new LinkedHashSet<>(fields);
        while(!out.isEmpty()){
            int n=out.size();
            for(D f:definitions)if(out.contains(f.s("parentId")))out.add(f.s("fieldId"));
            if(n==out.size())break;
        }
        return out;
    }
    List<D> match(List<D> rows,D q,boolean search){
        return filtered(rows,q,expanded(q.ids("fieldIds")),search);
    }
    static List<D> filtered(List<D> rows,D q,Set<String> fields,boolean search){
        String words=lower(q.s("q"));
        Comparator<D> order=switch(q.s("sort",search?"updated_desc":"year_desc")){
            case "year_desc"->Comparator.<D>comparingLong(Records::year).reversed();
            case "citations_desc"->Comparator.<D>comparingLong(a->a.containsKey("citationCount")?a.n("citationCount"):a.o("paper").n("citationCount")).reversed();
            case "relevance"->Comparator.<D>comparingInt(a->includes(a.s("title"),words)?1:0).reversed();
            default->Comparator.<D,String>comparing(a->a.s("updatedAt")).reversed();
        };
        return matching(rows.stream(),q,fields).sorted(order.thenComparing(x->x.s("achievementId"))).toList();
    }
    static java.util.stream.Stream<D> matching(java.util.stream.Stream<D> rows,D q,Set<String> fields){
        List<String> types=q.ids("types"), inst=q.ids("institutionIds"), authors=q.ids("authorIds").stream().map(Records::scholarId).toList(), sources=q.ids("sources"),
            coauthors=q.ids("coauthorIds").stream().map(Records::scholarId).toList();
        String fieldBucket=q.s("fieldBucket");
        String words=lower(q.s("q"));
        long y0=q.n("yearFrom"),y1=q.n("yearTo");
        return rows.filter(x->types.isEmpty()||types.contains(x.s("type"))).filter(x->y0==0||Records.year(x)>=y0)
            .filter(x->y1==0||(Records.year(x)>0&&Records.year(x)<=y1))
            .filter(x->switch(q.s("dataScope")){case "REAL"->!Governance.simulated(x);case "SIMULATED"->Governance.simulated(x);default->true;})
            .filter(x->sources.isEmpty()||sources.contains(x.o("source").s("name")))
            .filter(x->(fields.isEmpty()||x.rows("fields").stream().anyMatch(f->fields.contains(f.s("fieldId"))))&&
                (fieldBucket.isBlank()||any(List.of(fieldBucket),x.rows("fields"),"fieldId"))&&
                any(inst,x.rows("institutions"),"institutionId")&&any(authors,x.rows("authors"),"scholarId")&&
                coauthors.stream().allMatch(id->Records.hasAuthor(x,id)))
            .filter(x->q.s("authorName").isBlank()||x.rows("authors").stream().anyMatch(a->includes(a.s("name"),q.s("authorName"))))
            .filter(x->{
                if(words.isBlank())return true;
                String corpus=lower(x.s("title")+" "+x.s("abstractText")+" "+join(x.rows("authors").stream().map(a->a.s("name")).toList()));
                return Arrays.stream(words.split("\\s+")).allMatch(corpus::contains);
            });
    }
    // Resolve only this response's buckets, inside one snapshot. Never cache private names.
    private List<D> labels(String kind,List<D> buckets){
        String table=switch(kind){
            case "fields","institutions"->kind;
            case "authors"->"scholars";
            default->null;
        };
        Map<String,D> names=table==null?Map.of():store.findMany(table,buckets.stream().map(b->b.s("key")).toList());
        return buckets.stream().map(b->{
            String id=b.s("key");
            D item=names.get(id);
            String label=item==null||kind.equals("authors")&&!Records.visible(item)?id:item.s("name",id);
            return d("key",id,"label",label,"count",b.n("doc_count"));
        }).toList();
    }
    D facets(D aggregations){
        return store.readSnapshot(()->{
            D result=d();
            for(String key:List.of("types","years","fields","institutions","authors","sources"))
                result.put(key,labels(key,aggregations.o(key).rows("buckets")));
            return result;
        });
    }
    List<D> buckets(List<D> list,Function<D,List<String>> values,String kind){
        var counts=new HashMap<String,Long>();
        for(D row:list)for(String key:new HashSet<>(values.apply(row)))if(key!=null&&!key.isBlank())counts.merge(key,1L,Long::sum);
        return labels(kind,counts.entrySet().stream().sorted(Map.Entry.<String,Long>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()))
            .map(e->d("key",e.getKey(),"doc_count",e.getValue())).toList());
    }
    D facets(List<D> list){
        return d("types",buckets(list,r->List.of(r.s("type")),"types"),"years",buckets(list,r->List.of(r.s("year")),"years"),
            "fields",buckets(list,r->r.rows("fields").stream().map(f->f.s("fieldId")).toList(),"fields"),
            "institutions",buckets(list,r->r.rows("institutions").stream().map(f->f.s("institutionId")).toList(),"institutions"),
            "authors",buckets(list,r->r.rows("authors").stream().map(a->a.s("scholarId")).toList(),"authors"),
            "sources",buckets(list,r->List.of(r.o("source").s("name")),"sources"));
    }
    private D scholarSummary(D s){
        return scholarSummary(s,id->store.find("institutions",id),id->store.find("fields",id));
    }
    private D scholarSummary(D s,Function<String,D> universities,Function<String,D> subjects){
        String orcid="";if(s.b("orcidPublic"))orcid=s.s("orcid").replaceFirst("^https://orcid\\.org/","");
        return s.select("scholarId","name","title").with("orcid",orcid.isEmpty()?null:orcid,
            "institutions",Records.refs("institutionId",s.get("institutionIds"),universities),
            "fields",Records.refs("fieldId",s.get("fieldIds"),subjects));
    }
    private D directory(D q){
        if(store instanceof Store.Sql sql)return store.readSnapshot(()->{
            D page=sql.query(c->SqlCatalog.directory(c,q));
            var people=page.rows("list").stream().filter(Records::visible).toList();
            var universities=store.findMany("institutions",people.stream().flatMap(s->s.ids("institutionIds").stream()).toList());
            var subjects=store.findMany("fields",people.stream().flatMap(s->s.ids("fieldIds").stream()).toList());
            return page.with("list",people.stream().map(s->scholarSummary(s,universities::get,subjects::get)
                .with("bindingStatus",s.s("bindingStatus","NO_PORTAL"))).toList());
        });
        String word=lower(q.s("q"));String urlFree=word.replaceFirst("^https?://orcid\\.org/","").replace("-","");
        var found=store.all("scholars").stream().filter(Records::visible).map(this::scholarSummary).filter(s->{
            if(word.isBlank())return true;
            if(!s.s("orcid").isBlank()&&lower(s.s("orcid")).replace("-","").equals(urlFree))return true;
            String scope=lower(s.s("name")+" "+s.s("title")+" "+join(s.rows("fields").stream().map(f->f.s("name")+" "+LABELS.getOrDefault(f.s("fieldId"),"")).toList())
                +" "+join(s.rows("institutions").stream().map(i->i.s("name")+" "+LABELS.getOrDefault(i.s("institutionId"),"")).toList()));
            return Arrays.stream(word.split("\\s+")).allMatch(scope::contains);
        }).sorted(Comparator.comparing(s->s.s("name"))).toList();
        D page=Records.page(found,q);
        return page.with("list",page.rows("list").stream().map(this::withBinding).toList());
    }
    private D withBinding(D s){
        D p=records.portal(s.s("scholarId"));
        return s.with("bindingStatus",p==null?"NO_PORTAL":p.s("bindingStatus"));
    }
    private D profileRecords(String scholar,D portal,D query,boolean countsOnly){
        List<String> hidden=portal==null?List.of():portal.ids("hiddenAchievements");
        // updatedAt is only available in the document, not in the relational index.
        if(store instanceof Store.Sql sql&&!query.s("sort").equals("updated_desc"))
            return sql.query(c->SqlCatalog.profile(c,scholar,hidden,query,countsOnly));
        var excluded=new HashSet<>(hidden);
        var works=records.authored(scholar).stream().filter(record->!excluded.contains(record.s("achievementId"))).toList();
        if(!countsOnly)return Records.page(match(works,query,false).stream().map(Records::summary).toList(),query);
        D counts=d("total",works.size());
        for(String type:Records.TYPE_ORDER)counts.put(type,works.stream().filter(r->r.s("type").equals(type)).count());
        return counts;
    }
    private D scholarPage(D s,Auth.Actor actor){
        String sid=s.s("scholarId");D portal=records.portal(sid);
        D counts=profileRecords(sid,portal,d(),true);
        D viewer=null;
        if(actor!=null){
            String active=store.all("claims").stream().filter(c->c.s("scholarId").equals(sid)&&c.s("accountId").equals(actor.id())&&
                Set.of("SUBMITTED","PENDING_REVIEW","RETURNED","APPEALING").contains(c.s("status"))).map(c->c.s("claimId")).findFirst().orElse(null);
            boolean claimed=portal!=null&&portal.s("bindingStatus").equals("CLAIMED"),mine=claimed&&portal.s("accountId").equals(actor.id());
            viewer=d("canClaim",actor.role().equals("SCHOLAR")&&!claimed&&active==null,"canManage",mine,"activeClaimId",active);
        }
        return scholarSummary(s).with("portal",portal==null?null:portal.select("portalId","bindingStatus"),
            "achievementCounts",counts,"viewerContext",viewer,"updatedAt",s.s("updatedAt"),"biography",portal==null?"":portal.s("biography"));
    }
    private List<D> fields(String parent,boolean children){
        Map<String,List<D>> byParent=new HashMap<>();
        for(D field:store.all("fields"))
            byParent.computeIfAbsent(field.s("parentId"),k->new ArrayList<>()).add(field);
        return fieldTree(byParent,parent,children?12:0);
    }
    private static List<D> fieldTree(Map<String,List<D>> byParent,String parent,int remaining){
        return byParent.getOrDefault(parent,List.of()).stream()
            .map(f->f.with("children",remaining>0?fieldTree(byParent,f.s("fieldId"),remaining-1):List.of())).toList();
    }
    Wire.Result run(Wire.Call c){
        D q=c.q;
        return switch(c.op){
            case "searchAchievements"->ok(index.search(q.with("fieldIds",new ArrayList<>(expanded(q.ids("fieldIds"))),
                "authorIds",q.ids("authorIds").stream().map(Records::scholarId).toList()),this));
            case "getAchievement"->ok(Records.detail(records.achievement(c.p.s("achievementId"))));
            case "listRelatedAchievements"->{
                String id=c.p.s("achievementId");
                long limit=q.n("limit")>0?q.n("limit"):5;
                if(index instanceof Index.Css css){
                    D origin=records.achievement(id);
                    List<D> existing=css.relatedCandidates(origin).stream().map(candidate->store.find("achievements",candidate))
                        .filter(Records::visible).toList();
                    Set<String> contributors=new HashSet<>(Analytics.authors(origin));
                    existing.forEach(item->contributors.addAll(Analytics.authors(item)));
                    contributors.removeIf(author->!Records.visible(store.find("scholars",author)));
                    yield ok(Recommendations.related(origin,existing,contributors,limit));
                }
                yield ok(analytics.related(id,limit));
            }
            case "suggestSearch"->{
                var hits=new LinkedHashMap<String,D>();String text=q.s("q"),kind=q.s("kind");
                var candidates=index instanceof Index.Css?
                    index.search(d("q",text,"sort","relevance","pageSize",50,"includeFacets",false),this).rows("list"):records.published();
                for(D rec:candidates){
                    if(!kind.equals("AUTHOR")&&includes(rec.s("title"),text))hits.put(rec.s("achievementId"),d("text",rec.s("title"),"kind","TITLE","resourceId",rec.s("achievementId")));
                    if(!kind.equals("TITLE"))for(D a:rec.rows("authors"))if(includes(a.s("name"),text))
                        hits.put(a.s("name")+a.s("scholarId"),d("text",a.s("name"),"kind","AUTHOR","resourceId",a.get("scholarId")));
                }yield ok(d("suggestions",limit(new ArrayList<>(hits.values()),q.n("limit")>0?q.n("limit"):10)));
            }
            case "listScholars"->ok(directory(q));
            case "getScholarPortal"->ok(store.readSnapshot(()->scholarPage(records.scholar(c.p.s("scholarId")),c.actor)));
            case "listScholarAchievements"->ok(store.readSnapshot(()->{
                String id=records.scholar(c.p.s("scholarId")).s("scholarId");
                return profileRecords(id,records.portal(id),q,false);
            }));
            case "listFields"->ok(d("list",fields(q.s("parentId"),q.b("includeChildren"))));
            case "listInstitutions"->ok(Records.page(store.all("institutions").stream().filter(i->includes(i.s("name")+" "+LABELS.getOrDefault(i.s("institutionId"),""),q.s("q"))).toList(),q));
            case "getStatsOverview","getFieldStats","getInstitutionStats","getStatsDashboard",
                 "getHotTopics","getCoauthorNetwork"->analytics.run(c);
            default->throw ApiError.missing();
        };
    }
}
