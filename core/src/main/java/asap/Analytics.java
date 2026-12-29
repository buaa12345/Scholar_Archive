package asap;

import java.util.*;
import java.util.function.Function;
import java.util.stream.*;
import static asap.Json.*;

final class Analytics {
    static final String ALGORITHM = "scholar-stats-1";
    private static final List<String> FILTERS = List.of("yearFrom","yearTo","types","dataScope","fieldIds","institutionIds","sources");
    private final Store store;
    private final Records records;
    private final Index.Css css;
    private volatile Snapshot current;

    Analytics(Discovery discovery){
        store=discovery.store;
        records=discovery.records;
        css=discovery.index instanceof Index.Css remote?remote:null;
    }

    private record Snapshot(String revision, String asOf, String classification, String legacyClassification, Iterable<D> rows,
                            Map<String,D> fields, Map<String,D> institutions, java.util.function.Supplier<Map<String,D>> scholars,
                            Map<String,D> results) {
        D metadata(D payload, D filters){
            return payload.with("scope","Published public records","dataScope",filters.s("dataScope","ALL"),
                "asOf",asOf,"dataVersion",revision,"sourceWatermark",revision,"classificationVersion",classification,
                "algorithmVersion",ALGORITHM,"filters",filters);
        }
        D cached(String key, java.util.function.Supplier<D> compute){
            D found=results.get(key);
            if(found!=null)return found;
            D calculated=compute.get();
            D previous=results.putIfAbsent(key,calculated);
            return previous==null?calculated:previous;
        }
    }

    private String revision(){
        D marker=store.find("meta","analytics");
        return marker==null?"initial":marker.s("revision");
    }

    private Snapshot snapshot() {
        String version=revision();
        Snapshot previous=current;
        if(previous!=null&&previous.revision.equals(version))return previous;
        synchronized(this){
            version=revision();
            if(current!=null&&current.revision.equals(version))return current;
            current=store.readSnapshot(()->{
                String revision=revision();
                Map<String,D> fields=lookup(store.all("fields"),"fieldId");
                String classification=taxonomyVersion(fields.values());
                D baseline=store.find("meta","analyticsLegacyClassification");
                String legacy=baseline==null?classification:baseline.s("version");
                var results=Collections.synchronizedMap(new LinkedHashMap<String,D>(32,.75f,true){
                    @Override protected boolean removeEldestEntry(Map.Entry<String,D> entry){return size()>64;}
                });
                Iterable<D> rows=()->stream(store.scan("achievements")).filter(Records::visible).iterator();
                // Default SQL dashboards never need the full scholar dictionary.
                var scholars=new java.util.function.Supplier<Map<String,D>>(){
                    private Map<String,D> visible;
                    public synchronized Map<String,D> get(){
                        if(visible==null)visible=lookup(store.project("scholars",r->Records.visible(r)?
                            r.select("scholarId","name","institutionIds"):null),"scholarId");
                        return visible;
                    }
                };
                return new Snapshot(revision,time(),classification,legacy,rows,fields,
                    lookup(store.all("institutions"),"institutionId"),scholars,results);
            });
            return current;
        }
    }
    private static Stream<D> stream(Iterable<D> rows){return StreamSupport.stream(rows.spliterator(),false);}

    private static Map<String,D> lookup(List<D> rows,String id){
        var byId=new TreeMap<String,D>();
        for(D row:rows)if(!row.s(id).isBlank())byId.merge(row.s(id),row,(a,b)->a.n("version")>=b.n("version")?a:b);
        return byId;
    }
    static String taxonomyVersion(Collection<D> fields){
        return signature(fields.stream().sorted(Comparator.comparing(f->f.s("fieldId")))
            .map(f->f.select("fieldId","parentId","name","version")).toList()).substring(0,16);
    }

    // A repeatable read covers every cursor page. Publish only if the source revision is still current.
    void warm(){
        D payload=store.readSnapshot(()->{
            D saved=store.find("statsSnapshot","dashboard");
            if(matches(revision(),saved))return null;
            return defaultDashboard(snapshot());
        });
        if(payload!=null)store.tx(Store.Scope.STATISTICS,()->{
            if(matches(revision(),payload))store.save("statsSnapshot","dashboard",payload);
            return null;
        });
    }

    Wire.Result run(Wire.Call call){
        return Wire.Result.ok(report(call.op,call.q));
    }

    D report(String op,D q){
        Snapshot previous=current;
        try{return store.readSnapshot(()->compute(op,q));}
        catch(ApiError failure){
            if(failure.status()==503&&previous!=null&&op.equals("getStatsDashboard")&&q.isEmpty()){
                D ready=previous.results.get("getStatsDashboard"+signature(d()));
                if(ready!=null)return ready.with("stale",true);
            }
            throw failure;
        }
    }
    private D defaultDashboard(Snapshot s){
        // One cold computation per snapshot, shared by the background refresh and public reads.
        synchronized(s){
            return s.cached("getStatsDashboard"+signature(d()),()->dashboard(s,d(),css));
        }
    }
    private D compute(String op,D q){
        boolean firstPage=q.n("fieldPage")<=1&&q.n("institutionPage")<=1&&(q.n("pageSize")==0||q.n("pageSize")==12);
        D selected=filters(q);
        // OpenAPI supplies dataScope=ALL even for a request with no query string.
        boolean unfiltered=selected.isEmpty()||selected.size()==1&&selected.s("dataScope").equals("ALL");
        if((op.equals("getStatsDashboard")&&firstPage||op.equals("getStatsOverview"))&&unfiltered){
            D saved=store.find("statsSnapshot","dashboard");
            if(!matches(revision(),saved))saved=defaultDashboard(snapshot());
            D result=saved.with("filters",selected);
            if(op.equals("getStatsOverview")){result.remove("fields");result.remove("institutions");}
            return result;
        }
        Snapshot s=snapshot();
        if(op.equals("getCoauthorNetwork")&&!q.s("scholarId").isBlank()&&!Records.visible(store.find("scholars",Records.scholarId(q.s("scholarId")))))
            throw ApiError.missing();
        return s.cached(op+signature(q),()->switch(op){
            case "getStatsDashboard"->dashboard(s,q,null);
            case "getStatsOverview"->s.metadata(rollup(s,q,null).overview(),filters(q));
            case "getFieldStats"->s.metadata(Records.page(rank(s,rollup(s,q,null).fields,false),q),filters(q));
            case "getInstitutionStats"->{
                var list=rank(s,rollup(s,q.with("q",""),null).institutions,true).stream()
                    .filter(r->includes(r.s("name")+" "+r.s("institutionId")+" "+
                        Discovery.LABELS.getOrDefault(r.s("institutionId"),""),q.s("q"))).toList();
                yield s.metadata(Records.page(list,q),filters(q).with("q",q.s("q")));
            }
            case "getHotTopics"->hotTopics(s,q);
            case "getCoauthorNetwork"->network(s,q);
            default->throw ApiError.missing();
        });
    }
    private static boolean matches(String revision,D saved){
        return saved!=null&&saved.s("dataVersion").equals(revision)&&saved.s("algorithmVersion").equals(ALGORITHM);
    }

    private static D filters(D q){return q.select(FILTERS.toArray(String[]::new));}
    private static Iterable<D> select(Snapshot s,D q){
        var fields=Discovery.expanded(q.ids("fieldIds"),s.fields.values());
        return ()->Discovery.matching(stream(s.rows),q,fields).iterator();
    }
    private static Set<String> ids(D row,String group,String key){
        return row.rows(group).stream().map(r->r.s(key)).filter(id->!id.isBlank())
            .collect(Collectors.toCollection(TreeSet::new));
    }
    static Set<String> authors(D row){
        return ids(row,"authors","scholarId").stream().map(Records::scholarId).collect(Collectors.toCollection(TreeSet::new));
    }
    private static Set<String> fieldIds(D row){return ids(row,"fields","fieldId");}
    private static Set<String> institutionIds(D row){return ids(row,"institutions","institutionId");}
    private static long citations(D row){return row.s("type").equals("PAPER")?Math.max(0,row.o("paper").n("citationCount")):0;}
    private static List<D> typeCounts(Map<String,Long> counts){
        return Records.TYPE_ORDER.stream().map(t->d("type",t,"count",counts.getOrDefault(t,0L))).toList();
    }
    private static List<D> trend(Map<Long,Long> years){
        return years.entrySet().stream().map(y->d("year",y.getKey(),"count",y.getValue())).toList();
    }
    private static String label(Map<String,D> catalog,String id){
        return catalog.containsKey(id)?catalog.get(id).s("name",id):id;
    }
    static class Counts {
        long count,citations,undated;
        final Map<String,Long> types=new HashMap<>();
        final Map<Long,Long> years=new TreeMap<>();

        void add(D row){
            add(row.s("type"),Records.year(row),1,Analytics.citations(row));
        }
        void add(String type,long year,long amount,long refs){
            count+=amount;citations+=refs;
            types.merge(type,amount,Long::sum);
            if(year>0)years.merge(year,amount,Long::sum);
            else undated+=amount;
        }
    }
    static final class Rollup {
        Counts totals=new Counts();
        long scholarCount;
        final Map<String,Counts> institutions=new TreeMap<>(),fields=new TreeMap<>();
        D overview(){
            return d("achievementCount",totals.count,"scholarCount",scholarCount,"institutionCount",institutions.size(),
                "paperCitationCount",totals.citations,"byType",typeCounts(totals.types),"byYear",trend(totals.years),
                "undatedCount",totals.undated,"fieldAssignments",fields.values().stream().mapToLong(c->c.count).sum(),
                "institutionAssignments",institutions.values().stream().mapToLong(c->c.count).sum());
        }
    }

    private Rollup rollup(Snapshot s,D q,Index.Css remote){
        if(store instanceof Store.Sql db)return db.query(c->SqlStats.aggregate(c,q,Discovery.expanded(q.ids("fieldIds"),s.fields.values()),remote));
        var result=new Rollup();
        var authors=new HashSet<String>();
        for(D row:select(s,q)){
            result.totals.add(row);
            for(String id:authors(row))if(s.scholars.get().containsKey(id))authors.add(id);
            for(String id:institutionIds(row))result.institutions.computeIfAbsent(id,k->new Counts()).add(row);
            for(String id:fieldIds(row))result.fields.computeIfAbsent(id,k->new Counts()).add(row);
        }
        result.scholarCount=authors.size();
        return result;
    }

    private static List<D> rank(Snapshot s,Map<String,Counts> groups,boolean institution){
        var sorted=groups.entrySet().stream()
            .sorted(Comparator.<Map.Entry<String,Counts>>comparingLong(e->e.getValue().count).reversed().thenComparing(Map.Entry::getKey))
            .toList();
        int rank=0;
        long previous=-1;
        var items=new ArrayList<D>();
        for(var entry:sorted){
            String id=entry.getKey();
            Counts group=entry.getValue();
            if(group.count!=previous)rank=items.size()+1;
            previous=group.count;
            items.add(d(institution?"institutionId":"fieldId",id,"name",label(institution?s.institutions:s.fields,id),
                "rank",rank,"achievementCount",group.count,"paperCitationCount",group.citations,
                "trend",trend(group.years),"byType",typeCounts(group.types)));
        }
        return items;
    }

    private D dashboard(Snapshot s,D q,Index.Css remote){
        var summary=rollup(s,q,remote);
        var page=d("pageSize",q.n("pageSize")>0?q.n("pageSize"):12);
        var fields=Records.page(rank(s,summary.fields,false),page.with("page",Math.max(1,q.n("fieldPage"))));
        var institutions=Records.page(rank(s,summary.institutions,true),page.with("page",Math.max(1,q.n("institutionPage"))));
        return s.metadata(summary.overview().with("fields",fields,"institutions",institutions),filters(q));
    }

    private record Period(long start,long end){
        D json(){return d("yearFrom",start,"yearTo",end);}
        long length(){return end-start+1;}
    }

    static Set<String> keywords(D row){
        if(!row.s("type").equals("PAPER"))return Set.of();
        return row.o("paper").ids("keywords").stream().map(Analytics::normalizedKeyword)
            .filter(k->!k.isBlank()).collect(Collectors.toCollection(TreeSet::new));
    }

    private static String normalizedKeyword(String value){return lower(value).replaceAll("\\s+"," ");}

    private record PeriodCounts(long total,long papers,Set<String> sources,Set<String> coverage,Set<String> versions,Set<String> rules,Map<String,Long> fields,
                                Map<String,Long> keywords,Map<String,Map<Long,Long>> keywordYears,Map<String,Map<String,Long>> keywordMonths,
                                Map<TopicPair,Long> cooccurrence) {}
    private record TopicPair(String first,String second){}

    private static String yearMonth(D row,long year){
        String raw=row.o("paper").s("publicationDate");
        if(raw.matches("\\d{4}-\\d{2}.*"))return raw.substring(0,7);
        return String.format(Locale.ROOT,"%04d-01",Math.max(1000,year));
    }

    private static PeriodCounts periodCounts(Iterable<D> rows,Period years,String classification,Set<String> selectedFields,
                                             String keyword,boolean collectTopics){
        long total=0,papers=0;
        Set<String> sources=new TreeSet<>(),coverage=new TreeSet<>(),versions=new TreeSet<>(),rules=new TreeSet<>();
        Map<String,Long> fields=new TreeMap<>(),keywords=new TreeMap<>();
        Map<String,Map<Long,Long>> trend=new HashMap<>();
        Map<String,Map<String,Long>> monthly=new HashMap<>();
        Map<TopicPair,Long> cooccurrence=new HashMap<>();
        for(D row:rows){
            long year=Records.year(row);
            if(year<years.start||year>years.end)continue;
            total++;
            D source=row.o("source");
            String name=source.s("name",source.s("sourceId","Unspecified source"));
            sources.add(name);
            coverage.add(row.s("_analyticsSourceId","legacy")+"|"+lower(name));
            versions.add(row.s("_classificationVersion",classification));
            rules.add(row.s("_analyticsSourceRule","legacy"));
            for(String field:fieldIds(row))if(selectedFields.isEmpty()||selectedFields.contains(field))fields.merge(field,1L,Long::sum);
            if(!row.s("type").equals("PAPER"))continue;
            papers++;
            String ym=yearMonth(row,year);
            List<String> keys=new ArrayList<>(keywords(row));
            if(!keyword.isBlank()){
                if(!keys.contains(keyword))continue;
                keywords.merge(keyword,1L,Long::sum);
                trend.computeIfAbsent(keyword,k->new TreeMap<>()).merge(year,1L,Long::sum);
                monthly.computeIfAbsent(keyword,k->new TreeMap<>()).merge(ym,1L,Long::sum);
                if(collectTopics)for(String other:keys){
                    int order=keyword.compareTo(other);
                    if(order!=0){
                        TopicPair pair=order<0?new TopicPair(keyword,other):new TopicPair(other,keyword);
                        cooccurrence.merge(pair,1L,Long::sum);
                    }
                }
                continue;
            }
            for(String key:keys){
                keywords.merge(key,1L,Long::sum);
                trend.computeIfAbsent(key,k->new TreeMap<>()).merge(year,1L,Long::sum);
                monthly.computeIfAbsent(key,k->new TreeMap<>()).merge(ym,1L,Long::sum);
            }
            if(collectTopics){
                for(int i=0;i<keys.size();i++)for(int j=i+1;j<keys.size();j++)cooccurrence.merge(new TopicPair(keys.get(i),keys.get(j)),1L,Long::sum);
            }
        }
        return new PeriodCounts(total,papers,sources,coverage,versions,rules,fields,keywords,trend,monthly,cooccurrence);
    }

    static D monthlyAnalytics(Map<String,Long> monthCounts,long currentCount){
        var sorted=new TreeMap<String,Long>(monthCounts);
        var months=new ArrayList<String>();
        if(!sorted.isEmpty()){
            java.time.YearMonth start=java.time.YearMonth.parse(sorted.firstKey());
            java.time.YearMonth end=java.time.YearMonth.parse(sorted.lastKey());
            java.time.YearMonth floor=end.minusMonths(119);
            if(start.isBefore(floor))start=floor;
            for(java.time.YearMonth m=start;!m.isAfter(end);m=m.plusMonths(1))months.add(m.toString());
        }
        var series=new ArrayList<D>(months.size());
        double[] vals=new double[months.size()];
        for(int i=0;i<months.size();i++){
            long c=sorted.getOrDefault(months.get(i),0L);
            vals[i]=c;
            double sum=0;int win=0;
            for(int j=Math.max(0,i-2);j<=i;j++){sum+=vals[j];win++;}
            double ma3=Math.round((sum/win)*10000.0)/10000.0;
            series.add(d("month",months.get(i),"count",c,"ma3",ma3));
        }
        Double growth6m=null;
        if(vals.length>=2){
            int half=Math.min(6,vals.length/2);
            double recentAvg=0,prevAvg=0;
            for(int i=vals.length-half;i<vals.length;i++)recentAvg+=vals[i];
            for(int i=vals.length-2*half;i<vals.length-half;i++)prevAvg+=vals[i];
            recentAvg/=half;prevAvg/=half;
            if(prevAvg>0)growth6m=Math.round(((recentAvg-prevAvg)/prevAvg)*10000.0)/10000.0;
        }
        double zScore=0.0;
        boolean isBurst=false;
        if(vals.length>=2){
            double latest=vals[vals.length-1];
            double mean=0;
            for(int i=0;i<vals.length-1;i++)mean+=vals[i];
            mean/=(vals.length-1);
            double var=0;
            for(int i=0;i<vals.length-1;i++){double diff=vals[i]-mean;var+=diff*diff;}
            double std=Math.sqrt(var/(vals.length-1));
            if(std>0)zScore=(latest-mean)/std;
            else if(latest>mean&&latest>=2)zScore=3.0;
            zScore=Math.round(zScore*10000.0)/10000.0;
            isBurst=zScore>=2.0&&latest>=2;
        }
        double growthFactor=growth6m==null?0.0:Math.max(0.0,Math.min(5.0,growth6m));
        double heatScore=Math.round((Math.log1p(Math.max(0,currentCount))*0.6+growthFactor*0.4+(isBurst?0.5:0.0))*10000.0)/10000.0;
        return d("monthlySeries",series,"growthRate6m",growth6m,"heatScore",heatScore,"zScore",zScore,"isBurst",isBurst);
    }

    private static D change(long before,long after,long beforeTotal,long afterTotal,String comparison){
        String status=comparison.equals("COMPARABLE")&&before==0?"NO_BASELINE":comparison;
        return d("previousCount",before,"currentCount",after,"previousShare",share(before,beforeTotal),"currentShare",share(after,afterTotal),
            "delta",comparison.equals("COMPARABLE")?after-before:null,"growthPercent",status.equals("COMPARABLE")?100.0*(after-before)/before:null,
            "comparison",status);
    }
    private static double share(long n,long total){return total==0?0:n/(double)total;}

    private static List<String> rankedUnion(Map<String,Long> before,Map<String,Long> after,long limit){
        Set<String> keys=new HashSet<>(before.keySet());
        keys.addAll(after.keySet());
        return keys.stream().sorted(Comparator.<String>comparingLong(k->after.getOrDefault(k,0L)).reversed()
            .thenComparing(Comparator.<String>comparingLong(k->before.getOrDefault(k,0L)).reversed()).thenComparing(Function.identity()))
            .limit(limit).toList();
    }

    private static D hotTopics(Snapshot s,D q){
        Set<String> domain=Discovery.expanded(q.s("fieldId").isBlank()?q.ids("fieldIds"):List.of(q.s("fieldId")),s.fields.values());
        var base=select(s,q.with("yearFrom",0,"yearTo",0));
        Iterable<D> relevant=()->stream(base).filter(r->domain.isEmpty()||!Collections.disjoint(domain,fieldIds(r))).iterator();
        var range=q.n("yearTo")>0?new LongSummaryStatistics():
            stream(relevant).mapToLong(Records::year).filter(y->y>=1000).summaryStatistics();
        long latest=range.getCount()==0?java.time.Year.now().getValue():range.getMax();
        long end=q.n("yearTo")>0?q.n("yearTo"):q.n("yearFrom")>0?Math.max(q.n("yearFrom"),latest):latest;
        long start=q.n("yearFrom")>0?q.n("yearFrom"):q.n("yearTo")>0||q.b("compareLatest")?end:
            range.getCount()==0?end:range.getMin();
        var now=new Period(start,end);
        long from=q.n("previousYearFrom"),to=q.n("previousYearTo");
        if((from==0)!=(to==0)||from>to)throw ApiError.field("previousYearFrom","Provide both years of an ordered comparison window.");
        var prior=from>0?new Period(from,to):new Period(start-now.length(),start-1);
        String keyword=normalizedKeyword(q.s("keyword"));
        var before=periodCounts(relevant,prior,s.legacyClassification,domain,keyword,false);
        var after=periodCounts(relevant,now,s.legacyClassification,domain,keyword,true);
        String comparison="COMPARABLE";
        if(now.length()!=prior.length()||prior.end+1!=now.start)comparison="WINDOW_MISMATCH";
        else if(before.total==0)comparison="NO_BASELINE";
        else if(!before.coverage.equals(after.coverage))comparison="SOURCE_COVERAGE_CHANGED";
        else if(!before.versions.equals(after.versions)||before.versions.size()!=1)comparison="CLASSIFICATION_CHANGED";
        else if(!before.rules.equals(after.rules))comparison="RULE_CHANGED";
        long max=q.n("limit")>0?q.n("limit"):20;
        String status=comparison;
        var fields=rankedUnion(before.fields,after.fields,max).stream().map(k->change(before.fields.getOrDefault(k,0L),
            after.fields.getOrDefault(k,0L),before.total,after.total,status).with("fieldId",k,"name",label(s.fields,k))).toList();
        var topicNames=keyword.isBlank()?rankedUnion(before.keywords,after.keywords,max):List.of(keyword);
        var topics=topicNames.stream().map(k->{
            Map<String,Long> mergedMonths=new TreeMap<>(before.keywordMonths.getOrDefault(k,Map.of()));
            after.keywordMonths.getOrDefault(k,Map.of()).forEach((m,c)->mergedMonths.merge(m,c,Long::sum));
            D ma=monthlyAnalytics(mergedMonths,after.keywords.getOrDefault(k,0L));
            return change(before.keywords.getOrDefault(k,0L),after.keywords.getOrDefault(k,0L),before.papers,after.papers,status)
                .with("text",k,"trend",trend(after.keywordYears.getOrDefault(k,Map.of())),"previousTrend",trend(before.keywordYears.getOrDefault(k,Map.of())))
                .with("monthlySeries",ma.get("monthlySeries"),"growthRate6m",ma.get("growthRate6m"),
                    "heatScore",ma.get("heatScore"),"zScore",ma.get("zScore"),"isBurst",ma.get("isBurst"));
        }).toList();
        var keywords=topics.stream().filter(k->k.n("currentCount")>0)
            .map(k->d("text",k.s("text"),"count",k.n("currentCount"),"weight",share(k.n("currentCount"),after.papers))).toList();
        var pairs=after.cooccurrence.entrySet().stream().sorted(Map.Entry.<TopicPair,Long>comparingByValue().reversed()
            .thenComparing(e->e.getKey().first).thenComparing(e->e.getKey().second)).limit(max)
            .map(e->d("first",e.getKey().first,"second",e.getKey().second,"count",e.getValue())).toList();
        return s.metadata(d("keywords",keywords,"topics",topics,"fields",fields,"cooccurrences",pairs,"comparison",comparison,
            "previousWindow",window(prior,before),"currentWindow",window(now,after)),
            filters(q).with("fieldId",q.s("fieldId"),"keyword",keyword));
    }

    private static D window(Period period,PeriodCounts counts){
        return period.json().with("achievementCount",counts.total,"paperCount",counts.papers,"sources",counts.sources,
            "sourceCoverage",counts.coverage,"classificationVersions",counts.versions,"ruleVersions",counts.rules);
    }

    record Edge(String first,String second){}
    record Graph(Map<String,Long> weights,Map<Edge,Long> edges,long nodeTotal,long edgeTotal){}
    private static Graph localGraph(Snapshot s,D q,String focus,String field){
        Map<Edge,Long> edges=new HashMap<>();
        Map<String,Long> weights=new HashMap<>();
        for(D row:select(s,q)){
            if(!field.isBlank()&&!fieldIds(row).contains(field))continue;
            List<String> group=authors(row).stream().filter(s.scholars.get()::containsKey).toList();
            if(!focus.isBlank()&&!group.contains(focus))continue;
            for(int i=0;i<group.size();i++){
                String a=group.get(i);
                weights.merge(a,1L,Long::sum);
                for(int j=i+1;j<group.size();j++)edges.merge(new Edge(a,group.get(j)),1L,Long::sum);
            }
        }
        return new Graph(weights,edges,weights.size(),edges.size());
    }
    private D network(Snapshot s,D q){
        String focus=Records.scholarId(q.s("scholarId")),field=q.s("fieldId");
        if(focus.isBlank()&&field.isBlank()&&q.ids("fieldIds").isEmpty())throw ApiError.field("scholarId","Provide a scholar or field.");
        long limit=q.n("limit")>0?q.n("limit"):200;
        Graph graph=store instanceof Store.Sql db?db.query(c->SqlStats.graph(c,q,
            Discovery.expanded(q.ids("fieldIds"),s.fields.values()),focus,field,limit)):localGraph(s,q,focus,field);
        var weights=graph.weights;
        var edges=graph.edges;
        var selected=weights.keySet().stream().sorted(Comparator.<String>comparingInt(id->focus.equals(id)?0:1)
            .thenComparing(Comparator.<String>comparingLong(weights::get).reversed()).thenComparing(Function.identity())).limit(limit).toList();
        Set<String> visible=new HashSet<>(selected);
        var shown=edges.entrySet().stream().filter(e->visible.contains(e.getKey().first)&&visible.contains(e.getKey().second))
            .sorted(Map.Entry.<Edge,Long>comparingByValue().reversed().thenComparing(e->e.getKey().first).thenComparing(e->e.getKey().second))
            .limit(2000).toList();
        Map<String,Map<String,Long>> neighbors=new LinkedHashMap<>();
        for(String id:selected)neighbors.put(id,new TreeMap<>());
        for(var edge:shown){
            Edge e=edge.getKey();
            neighbors.get(e.first).put(e.second,edge.getValue());
            neighbors.get(e.second).put(e.first,edge.getValue());
        }
        Map<String,String> groups=communities(neighbors);
        var profiles=store.findMany("scholars",selected);
        var nodes=selected.stream().map(id->{
            D scholar=profiles.get(id);
            String institution=scholar.ids("institutionIds").stream().findFirst().orElse("");
            int degree=neighbors.get(id).size();
            return d("scholarId",id,"name",scholar.s("name"),"institutionName",institution.isBlank()?null:label(s.institutions,institution),
                "weight",weights.get(id),"degree",degree,"degreeCentrality",share(degree,selected.size()-1),"communityId",groups.get(id));
        }).toList();
        var links=shown.stream().map(e->d("sourceScholarId",e.getKey().first,"targetScholarId",e.getKey().second,"weight",e.getValue())).toList();
        return s.metadata(d("nodes",nodes,"edges",links,"truncated",graph.nodeTotal>nodes.size()||graph.edgeTotal>links.size(),
            "nodeTotal",graph.nodeTotal,"edgeTotal",graph.edgeTotal),filters(q).with("scholarId",focus,"fieldId",field));
    }

    // Deterministic Louvain modularity optimization (Phase 1 local moving + Phase 2 aggregation).
    static Map<String,String> communities(Map<String,Map<String,Long>> neighbors){
        if(neighbors.isEmpty())return Map.of();
        List<String> origNodes=new ArrayList<>(new TreeSet<>(neighbors.keySet()));
        int origN=origNodes.size();
        Map<String,Integer> index=new HashMap<>();
        for(int i=0;i<origN;i++)index.put(origNodes.get(i),i);
        int n=origN;
        @SuppressWarnings("unchecked")
        Map<Integer,Double>[] adj=new Map[n];
        double m2=0.0;
        for(int i=0;i<n;i++){
            adj[i]=new TreeMap<>();
            Map<String,Long> row=neighbors.getOrDefault(origNodes.get(i),Map.of());
            for(var e:row.entrySet()){
                Integer j=index.get(e.getKey());
                if(j!=null&&e.getValue()>0){
                    double w=e.getValue().doubleValue();
                    adj[i].merge(j,w,Double::sum);
                    m2+=w;
                }
            }
        }
        int[] origToCurr=new int[origN];
        for(int i=0;i<origN;i++)origToCurr[i]=i;
        if(m2>0){
            for(int level=0;level<10;level++){
                int[] comm=new int[n];
                double[] deg=new double[n],sigmaTot=new double[n];
                for(int i=0;i<n;i++){
                    comm[i]=i;
                    double ki=0.0;
                    for(double w:adj[i].values())ki+=w;
                    deg[i]=ki;sigmaTot[i]=ki;
                }
                boolean movedAny=false;
                for(int pass=0;pass<30;pass++){
                    boolean changed=false;
                    for(int i=0;i<n;i++){
                        int oldC=comm[i];
                        double ki=deg[i];
                        sigmaTot[oldC]-=ki;
                        Map<Integer,Double> neighWeights=new TreeMap<>();
                        neighWeights.put(oldC,0.0);
                        for(var e:adj[i].entrySet()){
                            int j=e.getKey();
                            if(j!=i)neighWeights.merge(comm[j],e.getValue(),Double::sum);
                        }
                        int bestC=oldC;
                        double bestGain=Double.NEGATIVE_INFINITY;
                        for(var e:neighWeights.entrySet()){
                            int c=e.getKey();
                            double gain=e.getValue()-(sigmaTot[c]*ki)/m2;
                            if(gain>bestGain+1e-12||(Math.abs(gain-bestGain)<=1e-12&&c<bestC)){
                                bestGain=gain;bestC=c;
                            }
                        }
                        comm[i]=bestC;
                        sigmaTot[bestC]+=ki;
                        if(bestC!=oldC){changed=true;movedAny=true;}
                    }
                    if(!changed)break;
                }
                if(!movedAny)break;
                Map<Integer,Integer> renumber=new TreeMap<>();
                for(int i=0;i<n;i++)renumber.computeIfAbsent(comm[i],k->renumber.size());
                int nextN=renumber.size();
                for(int o=0;o<origN;o++)origToCurr[o]=renumber.get(comm[origToCurr[o]]);
                if(nextN==n)break;
                @SuppressWarnings("unchecked")
                Map<Integer,Double>[] nextAdj=new Map[nextN];
                for(int i=0;i<nextN;i++)nextAdj[i]=new TreeMap<>();
                for(int i=0;i<n;i++){
                    int ci=renumber.get(comm[i]);
                    for(var e:adj[i].entrySet()){
                        int cj=renumber.get(comm[e.getKey()]);
                        nextAdj[ci].merge(cj,e.getValue(),Double::sum);
                    }
                }
                adj=nextAdj;n=nextN;
            }
        }
        Map<Integer,String> canonical=new HashMap<>();
        for(int o=0;o<origN;o++)canonical.putIfAbsent(origToCurr[o],origNodes.get(o));
        var labels=new TreeMap<String,String>();
        for(int o=0;o<origN;o++)labels.put(origNodes.get(o),canonical.get(origToCurr[o]));
        return labels;
    }

    D precomputeRecommendations(int topK){
        int k=Math.max(1,topK);
        return store.readSnapshot(()->{
            Snapshot s=snapshot();
            var computed=Recommendations.precomputeTopK(s.rows,s.scholars.get().keySet(),k);
            for(var entry:computed.entrySet())s.cached("related-top"+k+":"+entry.getKey(),entry::getValue);
            return d("count",computed.size(),"topK",k,"snapshotVersion",s.revision);
        });
    }

    D related(String id,long limit){
        return store.readSnapshot(()->{
            Snapshot s=snapshot();
            D origin=records.achievement(id);
            long topK=Math.max(20,limit);
            D full=s.cached("related-top"+topK+":"+id,()->Recommendations.related(origin,s.rows,s.scholars.get().keySet(),topK));
            return Recommendations.slice(full,limit);
        });
    }
}
