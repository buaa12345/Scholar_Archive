package asap;
import java.io.*;
import java.util.*;
import org.apache.lucene.index.*;
import org.apache.lucene.search.*;
import static asap.Json.*;

/** Sequential, column-only aggregation. No stored JSON or SQL on the query path. */
final class Totals extends SimpleCollector {
    static final class Bucket {
        final String id,name;
        long count,citations;
        final Map<Integer,Long> years=new TreeMap<>();
        Bucket(String key,String label){id=key;name=label;}
        void add(int year,long c){
            count++;citations+=c;
            if(year>0)years.merge(year,1L,Long::sum);
        }
        List<D> trend(){return years.entrySet().stream().map(e->d("year",e.getKey(),"count",e.getValue())).toList();}
        List<D> byType(){return List.of(d("type","PAPER","count",count));}
        D item(String key,int rank){return d("rank",rank,key+"Id",id,"name",name,"achievementCount",count,
            "paperCitationCount",citations,"byType",byType(),"trend",trend());}
    }
    static final class Group {
        static final Comparator<Bucket> ORDER=Comparator.<Bucket>comparingLong(b->-b.count).thenComparing(b->b.id);
        final String key;
        final Map<String,Bucket> map=new HashMap<>();
        private volatile List<Bucket> ordered;
        long assignments;
        SortedSetDocValues values;
        Bucket[] lookup;
        Group(String name){key=name;}
        void open(LeafReader reader)throws IOException{
            values=DocValues.getSortedSet(reader,key);
            lookup=new Bucket[Math.toIntExact(values.getValueCount())];
        }
        void add(int doc,int year,long c,boolean countsOnly)throws IOException{
            if(!values.advanceExact(doc))return;
            for(int i=0,n=values.docValueCount();i<n;i++){
                int ord=(int)values.nextOrd();
                Bucket b=lookup[ord];
                if(b==null){
                    String text=values.lookupOrd(ord).utf8ToString();
                    int sep=text.indexOf('\t');
                    b=lookup[ord]=map.computeIfAbsent(text.substring(0,sep),id->new Bucket(id,text.substring(sep+1)));
                }
                if(countsOnly)b.count++;
                else {b.add(year,c);assignments++;}
            }
        }
        // Groups are immutable after collection. Reuse the order across directory and ranking pages.
        synchronized List<Bucket> sorted(){
            if(ordered==null)ordered=map.values().stream().sorted(ORDER).toList();
            return ordered;
        }
        List<D> facets(){
            List<Bucket> best=ordered;
            if(best==null&&map.size()>100){
                var heap=new PriorityQueue<Bucket>(100,ORDER.reversed());
                for(Bucket b:map.values()){
                    if(heap.size()<100)heap.add(b);
                    else if(ORDER.compare(b,heap.peek())<0){heap.remove();heap.add(b);}
                }
                best=heap.stream().sorted(ORDER).toList();
            }
            return (best==null?sorted():best).stream().limit(100).map(b->d("key",b.id,"label",b.name,"count",b.count)).toList();
        }
        D directory(D q){
            int page=positive(q,"page",1),size=positive(q,"pageSize",20);
            long offset=(page-1L)*size;
            var list=new ArrayList<D>();
            var rows=sorted();
            String text=lower(q.s("q"));
            int total=0;
            if(text.isEmpty()){
                total=rows.size();
                for(int i=(int)Math.min(total,offset);i<total&&list.size()<size;i++)list.add(reference(rows.get(i)));
            }else for(var b:rows){
                if(!lower(b.name).contains(text))continue;
                if(total>=offset&&list.size()<size)list.add(reference(b));
                total++;
            }
            return d("list",list,"total",total,"page",page,"pageSize",size);
        }
        private D reference(Bucket b){return d(key+"Id",b.id,"name",b.name);}
        D ranking(String name,int page,int size){
            List<Bucket> rows=name.isBlank()?sorted():sorted().stream().filter(b->includes(b.name,name)).toList();
            var result=new ArrayList<D>();
            int start=(int)Math.min(rows.size(),(page-1L)*size);
            for(int i=start;i<Math.min(rows.size(),start+size);i++)result.add(rows.get(i).item(key,i+1));
            return d("page",page,"pageSize",size,"total",rows.size(),"list",result);
        }
        void finish(){values=null;lookup=null;}
    }
    final Group field=new Group("field"),institution=new Group("institution"),source=new Group("source");
    final Bucket all=new Bucket("all","Papers");
    private final boolean countsOnly;
    Totals(){this(false);}
    Totals(boolean countsOnly){this.countsOnly=countsOnly;}
    long bylines,undated;
    NumericDocValues years,refs,names;
    public ScoreMode scoreMode(){return ScoreMode.COMPLETE_NO_SCORES;}
    protected void doSetNextReader(LeafReaderContext ctx)throws IOException{
        var r=ctx.reader();
        if(!countsOnly){
            years=DocValues.getNumeric(r,"year");refs=DocValues.getNumeric(r,"citations");names=DocValues.getNumeric(r,"bylines");
        }
        field.open(r);institution.open(r);source.open(r);
    }
    public void collect(int doc)throws IOException{
        int y=0;
        long c=0;
        if(countsOnly)all.count++;
        else{
            if(years.advanceExact(doc))y=(int)years.longValue();
            if(refs.advanceExact(doc))c=refs.longValue();
            if(names.advanceExact(doc))bylines+=names.longValue();
            if(y==0)undated++;
            all.add(y,c);
        }
        field.add(doc,y,c,countsOnly);institution.add(doc,y,c,countsOnly);source.add(doc,y,c,countsOnly);
    }
    void release(){field.finish();institution.finish();source.finish();years=refs=names=null;}
    D facets(){return d("types",List.of(d("key","PAPER","label","Paper","count",all.count)),
        "sources",source.facets(),"institutions",institution.facets(),"fields",field.facets(),"authors",List.of());}
    D dashboard(D q){
        int size=positive(q,"pageSize",10);
        return d("achievementCount",all.count,"paperCitationCount",all.citations,"scholarCount",0,"authorMentions",bylines,
            "institutionCount",institution.map.size(),"institutionAssignments",institution.assignments,"fieldAssignments",field.assignments,
            "undatedCount",undated,"byYear",all.trend(),"byType",all.byType(),"sources",source.facets(),
            "fields",field.ranking("",positive(q,"fieldPage",1),size),
            "institutions",institution.ranking("",positive(q,"institutionPage",1),size));
    }
    static int positive(D q,String key,int fallback){return q.n(key)>0?(int)Math.min(q.n(key),Integer.MAX_VALUE):fallback;}
}
