package asap;

import java.util.*;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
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
        return matching(rows.stream(),q,fields).sorted(order(q,search)).toList();
    }
    private static Comparator<D> order(D q,boolean search){
        String words=lower(q.s("q"));
        Comparator<D> order=switch(q.s("sort",search?"updated_desc":"year_desc")){
            case "year_desc"->Comparator.<D>comparingLong(Records::year).reversed();
            case "citations_desc"->Comparator.<D>comparingLong(a->a.containsKey("citationCount")?a.n("citationCount"):a.o("paper").n("citationCount")).reversed();
            case "relevance"->Comparator.<D>comparingInt(a->!words.isEmpty()&&lower(a.s("title")).contains(words)?1:0).reversed();
            default->Comparator.<D,String>comparing(a->a.s("updatedAt")).reversed();
        };
        return order.thenComparing(x->x.s("achievementId"));
    }
    static java.util.stream.Stream<D> matching(java.util.stream.Stream<D> rows,D q,Set<String> fields){
        return rows.filter(predicate(q,fields));
    }
    private static Predicate<D> predicate(D q,Set<String> fields){
        List<String> types=q.ids("types"), inst=q.ids("institutionIds"), authors=q.ids("authorIds").stream().map(Records::scholarId).toList(), sources=q.ids("sources"),
            coauthors=q.ids("coauthorIds").stream().map(Records::scholarId).toList();
        String fieldBucket=q.s("fieldBucket");
        String words=lower(q.s("q"));
        String[] tokens=words.split("\\s+");
        long y0=q.n("yearFrom"),y1=q.n("yearTo");
        return x->{
            if(!types.isEmpty()&&!types.contains(x.s("type")))return false;
            if(y0>0&&Records.year(x)<y0||y1>0&&(Records.year(x)<=0||Records.year(x)>y1))return false;
            if(q.s("dataScope").equals("REAL")&&Governance.simulated(x)||
                q.s("dataScope").equals("SIMULATED")&&!Governance.simulated(x))return false;
            if(!sources.isEmpty()&&!sources.contains(x.o("source").s("name")))return false;
            if(!fields.isEmpty()&&x.rows("fields").stream().noneMatch(f->fields.contains(f.s("fieldId"))))return false;
            if(!fieldBucket.isBlank()&&!any(List.of(fieldBucket),x.rows("fields"),"fieldId"))return false;
            if(!inst.isEmpty()&&!any(inst,x.rows("institutions"),"institutionId"))return false;
            if(!authors.isEmpty()&&!any(authors,x.rows("authors"),"scholarId"))return false;
            for(String id:coauthors)if(!Records.hasAuthor(x,id))return false;
            if(!q.s("authorName").isBlank()&&x.rows("authors").stream().noneMatch(a->includes(a.s("name"),q.s("authorName"))))return false;
            if(words.isBlank())return true;
            String corpus=lower(x.s("title")+" "+x.s("abstractText")+" "+join(x.rows("authors").stream().map(a->a.s("name")).toList()));
            for(String token:tokens)if(!corpus.contains(token))return false;
            return true;
        };
    }
    private static final Map<String,String> FACET_TABLES=Map.of("fields","fields","institutions","institutions","authors","scholars");
    private List<D> labels(String kind,List<D> buckets){
        String table=FACET_TABLES.get(kind);
        Map<String,D> names=table==null?Map.of():store.findMany(table,buckets.stream().map(b->b.s("key")).toList());
        return labels(kind,buckets,names);
    }
    private static List<D> labels(String kind,List<D> buckets,Map<String,D> names){
        return buckets.stream().map(b->{
            String id=b.s("key");
            D item=names.get(id);
            String label=item==null||kind.equals("authors")&&!Records.visible(item)?id:item.s("name",id);
            return d("key",id,"label",label,"count",b.n("doc_count"));
        }).toList();
    }
    // The six aggregations contain at most 100 buckets each. Resolve public names and
    // the index watermark in one statement, without retaining names between requests.
    D searchMetadata(D aggregations){
        if(store instanceof Store.Sql sql){
            Map<String,List<String>> keys=new LinkedHashMap<>();
            FACET_TABLES.forEach((kind,table)->keys.put(table,aggregations.o(kind).rows("buckets").stream().map(b->b.s("key")).toList()));
            keys.put("meta",List.of("index"));
            var rows=sql.query(c->SqlCatalog.searchMetadata(c,keys));
            D result=d();
            for(String key:List.of("types","years","fields","institutions","authors","sources")){
                var names=rows.getOrDefault(FACET_TABLES.get(key),Map.of());
                result.put(key,labels(key,aggregations.o(key).rows("buckets"),names));
            }
            return d("facets",result,"dataUpdatedAt",rows.getOrDefault("meta",Map.of()).getOrDefault("index",d()).get("updated"));
        }
        return store.readSnapshot(()->{
            D result=d();
            for(String key:List.of("types","years","fields","institutions","authors","sources"))
                result.put(key,labels(key,aggregations.o(key).rows("buckets")));
            D meta=store.find("meta","index");
            return d("facets",result,"dataUpdatedAt",meta==null?null:meta.get("updated"));
        });
    }
    private List<D> buckets(String kind,Map<String,Long> counts){
        return labels(kind,counts.entrySet().stream().sorted(Map.Entry.<String,Long>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()))
            .map(e->d("key",e.getKey(),"doc_count",e.getValue())).toList());
    }
    private static final Map<String,Function<D,List<String>>> FACETS=Map.of(
        "types",r->List.of(r.s("type")),"years",r->List.of(r.s("year")),
        "fields",r->r.rows("fields").stream().map(f->f.s("fieldId")).toList(),
        "institutions",r->r.rows("institutions").stream().map(f->f.s("institutionId")).toList(),
        "authors",r->r.rows("authors").stream().map(a->a.s("scholarId")).toList(),
        "sources",r->List.of(r.o("source").s("name")));

    // Keep just the requested result window, counting all matches and their facets in the same pass.
    D localPage(Consumer<Consumer<D>> scan,D q){
        long page=Math.max(1,q.n("page")),size=q.n("pageSize")>0?q.n("pageSize"):20;
        long window=page>Long.MAX_VALUE/size?Long.MAX_VALUE:page*size;
        boolean facets=!Boolean.FALSE.equals(q.get("includeFacets"));
        Map<String,Map<String,Long>> counts=new TreeMap<>();
        if(facets)FACETS.keySet().forEach(key->counts.put(key,new HashMap<>()));
        Comparator<D> order=order(q,true);
        var top=new PriorityQueue<D>(order.reversed());
        var matches=predicate(q,new HashSet<>(q.ids("fieldIds")));
        class Window implements Consumer<D>{
            long total;
            public void accept(D row){
                if(row.b("isWithdrawn")||!matches.test(row))return;
                total++;
                if(top.size()<window)top.add(row);
                else if(order.compare(row,top.peek())<0){top.poll();top.add(row);}
                if(facets)FACETS.forEach((key,values)->{
                    var group=counts.get(key);
                    for(String id:new HashSet<>(values.apply(row)))if(!id.isBlank())group.merge(id,1L,Long::sum);
                });
            }
        }
        var result=new Window();
        scan.accept(result);
        D groups=d();
        counts.forEach((key,group)->groups.put(key,buckets(key,group)));
        var list=top.stream().sorted(order).skip(window-size).map(Index.Results::withoutIndexFields).toList();
        return d("list",list,"total",result.total,"page",page,"pageSize",size,"facets",facets?groups:null);
    }
    private D institutions(D q){
        if(store instanceof Store.Sql sql)return store.readSnapshot(()->sql.query(c->SqlCatalog.institutions(c,q)));
        return Records.page(store.all("institutions").stream()
            .filter(i->includes(i.s("name")+" "+LABELS.getOrDefault(i.s("institutionId"),""),q.s("q"))).toList(),q);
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
    private D related(Index.Css css,String id,long limit){
        // Do not hold an RDS connection during the external index request.
        List<String> ids=css.relatedCandidates(records.achievement(id));
        return store.readSnapshot(()->{
            var keys=new LinkedHashSet<>(ids);
            keys.add(id);
            var works=store.findMany("achievements",keys);
            D origin=works.get(id);
            if(!Records.visible(origin))throw ApiError.missing();
            List<D> existing=ids.stream().distinct().map(works::get).filter(Records::visible).toList();
            Set<String> contributors=new HashSet<>(Analytics.authors(origin));
            existing.forEach(item->contributors.addAll(Analytics.authors(item)));
            var people=store.findMany("scholars",contributors);
            contributors.removeIf(author->!Records.visible(people.get(author)));
            return Recommendations.related(origin,existing,contributors,limit);
        });
    }

    private D suggestions(D q){
        var hits=new LinkedHashMap<String,D>();
        String text=q.s("q"),kind=q.s("kind");
        long max=q.n("limit")>0?q.n("limit"):10;
        Iterable<D> candidates=index instanceof Index.Css css?css.suggestions(text):store.scan("achievements");
        for(D rec:candidates){
            if(!Records.visible(rec))continue;
            if(!kind.equals("AUTHOR")&&includes(rec.s("title"),text))
                hits.put(rec.s("achievementId"),d("text",rec.s("title"),"kind","TITLE","resourceId",rec.s("achievementId")));
            if(!kind.equals("TITLE"))for(D a:rec.rows("authors"))if(includes(a.s("name"),text))
                hits.put(a.s("name")+a.s("scholarId"),d("text",a.s("name"),"kind","AUTHOR","resourceId",a.get("scholarId")));
            if(hits.size()>=max)break;
        }
        return d("suggestions",limit(new ArrayList<>(hits.values()),max));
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
                if(index instanceof Index.Css css)yield ok(related(css,id,limit));
                yield ok(analytics.related(id,limit));
            }
            case "suggestSearch"->ok(index instanceof Index.Css?suggestions(q):store.readSnapshot(()->suggestions(q)));
            case "listScholars"->ok(directory(q));
            case "getScholarPortal"->ok(store.readSnapshot(()->scholarPage(records.scholar(c.p.s("scholarId")),c.actor)));
            case "listScholarAchievements"->ok(store.readSnapshot(()->{
                String id=records.scholar(c.p.s("scholarId")).s("scholarId");
                return profileRecords(id,records.portal(id),q,false);
            }));
            case "listFields"->ok(d("list",fields(q.s("parentId"),q.b("includeChildren"))));
            case "listInstitutions"->ok(institutions(q));
            case "getStatsOverview","getFieldStats","getInstitutionStats","getStatsDashboard",
                 "getHotTopics","getCoauthorNetwork"->analytics.run(c);
            default->throw ApiError.missing();
        };
    }
}
