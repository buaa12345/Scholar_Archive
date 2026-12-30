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
        int[] kinds;
        final NavigableMap<Integer,Long> years=new TreeMap<>();
        int[] bins;
        Bucket(String key,String label){id=key;name=label;}
        void add(int year,long c,int kind){
            if(kind!=0){
                if(kinds==null)kinds=new int[Build.KINDS.size()];
                kinds[kind]++;
            }
            count++;citations+=c;
            if(year>0)years.merge(year,1L,Long::sum);
        }
        void increment(int slot,int width){
            count++;
            if(slot<0)return;
            if(bins==null)bins=new int[width];
            bins[slot]++;
        }
        long between(int from,int to,int base){
            if(from>to)return 0;
            if(bins==null)return years.subMap(from,true,to,true).values().stream().mapToLong(Long::longValue).sum();
            long sum=0;
            for(int i=Math.max(0,from-base);i<bins.length&&i<=to-base;i++)sum+=bins[i];
            return sum;
        }
        void mergeCounts(Bucket other){
            count+=other.count;
            if(other.bins==null)return;
            if(bins==null)bins=other.bins;
            else for(int i=0;i<bins.length;i++)bins[i]+=other.bins[i];
        }
        List<D> trend(){return years.entrySet().stream().map(e->d("year",e.getKey(),"count",e.getValue())).toList();}
        List<D> byType(){
            var result=new ArrayList<D>();
            long papers=count;
            for(int i=1;i<Build.KINDS.size();i++){
                int n=kinds==null?0:kinds[i];
                papers-=n;
                result.add(d("type",Build.KINDS.get(i),"count",n));
            }
            result.add(0,d("type","PAPER","count",papers));
            return result;
        }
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
        // One byte per document only for small single-valued dictionaries. Zero means absent.
        Map<Integer,byte[]> ordinals;
        byte[] column;
        Bucket[] lookup;
        Group(String name){key=name;}
        void open(LeafReaderContext ctx,boolean preload)throws IOException{
            LeafReader reader=ctx.reader();
            values=DocValues.getSortedSet(reader,key);
            lookup=new Bucket[Math.toIntExact(values.getValueCount())];
            if(preload&&lookup.length>0&&lookup.length<=255&&DocValues.unwrapSingleton(values)!=null){
                if(ordinals==null)ordinals=new HashMap<>();
                ordinals.put(ctx.ord,new byte[reader.maxDoc()]);
            }
            column=ordinals==null?null:ordinals.get(ctx.ord);
        }
        private Bucket bucket(int ord)throws IOException{
            Bucket b=lookup[ord];
            if(b==null){
                String text=values.lookupOrd(ord).utf8ToString();
                int sep=text.indexOf('\t');
                b=lookup[ord]=map.computeIfAbsent(text.substring(0,sep),id->new Bucket(id,text.substring(sep+1)));
            }
            return b;
        }
        void add(int doc,int year,long c,int kind,boolean countsOnly,int slot,int width)throws IOException{
            if(countsOnly&&column!=null){
                int code=Byte.toUnsignedInt(column[doc]);
                if(code!=0)bucket(code-1).increment(slot,width);
                return;
            }
            if(!values.advanceExact(doc))return;
            for(int i=0,n=values.docValueCount();i<n;i++){
                int ord=(int)values.nextOrd();
                if(column!=null)column[doc]=(byte)(ord+1);
                Bucket b=bucket(ord);
                if(countsOnly)b.increment(slot,width);
                else {b.add(year,c,kind);assignments++;}
            }
        }
        void slice(Group target,int from,int to,int base){
            for(Bucket b:map.values()){
                long n=b.between(from,to,base);
                if(n>0){
                    var selected=new Bucket(b.id,b.name);
                    selected.count=n;
                    target.map.put(b.id,selected);
                }
            }
        }
        void mergeCounts(Group other){
            other.map.forEach((id,b)->map.merge(id,b,(left,right)->{
                left.mergeCounts(right);
                return left;
            }));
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
        void finish(){values=null;lookup=null;column=null;}
    }
    final Group field=new Group("field"),institution=new Group("institution"),source=new Group("source");
    final Bucket all=new Bucket("all","Records");
    final Bucket[] types={new Bucket("PAPER","Paper"),new Bucket("PATENT","Patent"),
        new Bucket("PROJECT","Research project"),new Bucket("AWARD","Award")};
    private final boolean countsOnly;
    private final int firstYear,width;
    private boolean preload;
    static Totals snapshot(IndexReader reader){
        Totals t=new Totals();
        // Only the initial full scan fills columns, before the reader accepts queries.
        t.preload=3L*reader.maxDoc()<=Math.min(64L*1024*1024,Runtime.getRuntime().maxMemory()/8);
        return t;
    }
    Totals(){this(false);}
    Totals(boolean countsOnly){this(countsOnly,1,0);}
    private Totals(boolean countsOnly,int firstYear,int width){
        this.countsOnly=countsOnly;this.firstYear=firstYear;this.width=width;
    }
    // Only retain a dense histogram when bounded by the whole snapshot's dimensions.
    int yearWidth(){
        var years=all.years;
        if(years.isEmpty())return 0;
        int span=years.lastKey()-years.firstKey()+1;
        long groups=1L+types.length+field.map.size()+institution.map.size()+source.map.size();
        return span<=512&&groups*span<=32768?span:0;
    }
    Totals facetCollector(){
        int span=yearWidth();
        Totals t=span==0?new Totals(true):new Totals(true,all.years.firstKey(),span);
        t.field.ordinals=field.ordinals;
        t.institution.ordinals=institution.ordinals;
        t.source.ordinals=source.ordinals;
        return t;
    }
    CollectorManager<Totals,Totals> facetManager(){
        return new CollectorManager<>(){
            public Totals newCollector(){return facetCollector();}
            public Totals reduce(Collection<Totals> results){
                Totals merged=facetCollector();
                for(var part:results){
                    part.release();
                    merged.all.mergeCounts(part.all);
                    for(int i=0;i<types.length;i++)merged.types[i].mergeCounts(part.types[i]);
                    merged.field.mergeCounts(part.field);
                    merged.institution.mergeCounts(part.institution);
                    merged.source.mergeCounts(part.source);
                }
                return merged;
            }
        };
    }
    Totals slice(int from,int to){
        if(countsOnly&&width==0)throw new IllegalStateException("No year breakdown");
        var selected=new Totals(true);
        selected.all.count=all.between(from,to,firstYear);
        for(int i=0;i<types.length;i++)selected.types[i].count=types[i].between(from,to,firstYear);
        field.slice(selected.field,from,to,firstYear);
        institution.slice(selected.institution,from,to,firstYear);
        source.slice(selected.source,from,to,firstYear);
        return selected;
    }
    long bylines,undated;
    long legacy,withCitations,withAbstract,withAffiliation,withLinkedAuthor;
    NumericDocValues years,refs,names,catalog;
    public ScoreMode scoreMode(){return ScoreMode.COMPLETE_NO_SCORES;}
    protected void doSetNextReader(LeafReaderContext ctx)throws IOException{
        var r=ctx.reader();
        catalog=DocValues.getNumeric(r,"catalog");
        if(!countsOnly||width>0)years=DocValues.getNumeric(r,"year");
        if(!countsOnly){refs=DocValues.getNumeric(r,"citations");names=DocValues.getNumeric(r,"bylines");}
        field.open(ctx,preload);institution.open(ctx,preload);source.open(ctx,preload);
    }
    public void collect(int doc)throws IOException{
        int y=0;
        long c=0;
        if(years!=null&&years.advanceExact(doc))y=(int)years.longValue();
        int slot=width==0||y==0?-1:y-firstYear;
        boolean known=catalog.advanceExact(doc);
        int flags=known?(int)catalog.longValue():0;
        int kind=flags&Build.KIND_MASK;
        if(countsOnly){
            all.increment(slot,width);
            types[kind].increment(slot,width);
        }else{
            if(kind==0&&refs.advanceExact(doc)&&refs.longValue()>=0){
                c=refs.longValue();
                if(known)withCitations++;
            }
            if(!known)legacy++;
            if(kind==0){
                if((flags&Build.ABSTRACT)!=0)withAbstract++;
                if((flags&Build.AFFILIATION)!=0)withAffiliation++;
                if((flags&Build.LINKED_AUTHOR)!=0)withLinkedAuthor++;
            }
            if(names.advanceExact(doc))bylines+=names.longValue();
            if(y==0)undated++;
            all.add(y,c,kind);
            types[kind].add(y,c,kind);
        }
        field.add(doc,y,c,kind,countsOnly,slot,width);
        institution.add(doc,y,c,kind,countsOnly,slot,width);
        source.add(doc,y,c,kind,countsOnly,slot,width);
    }
    void release(){field.finish();institution.finish();source.finish();years=refs=names=catalog=null;}
    D facets(){return d("types",Arrays.stream(types)
        .filter(b->b.count>0).map(b->d("key",b.id,"label",b.name,"count",b.count)).toList(),
        "sources",source.facets(),"institutions",institution.facets(),"fields",field.facets(),"authors",List.of());}
    D dashboard(D q){
        int size=positive(q,"pageSize",10);
        return d("achievementCount",all.count,"paperCitationCount",all.citations,"scholarCount",0,"authorMentions",bylines,
            "paperCoverage",legacy!=0?null:d("total",types[0].count,"citations",withCitations,"abstracts",withAbstract,
                "affiliations",withAffiliation,"linkedAuthors",withLinkedAuthor),
            "institutionCount",institution.map.size(),"institutionAssignments",institution.assignments,"fieldAssignments",field.assignments,
            "undatedCount",undated,"byYear",all.trend(),"byType",all.byType(),"sources",source.facets(),
            "fields",field.ranking("",positive(q,"fieldPage",1),size),
            "institutions",institution.ranking("",positive(q,"institutionPage",1),size));
    }
    static int positive(D q,String key,int fallback){return q.n(key)>0?(int)Math.min(q.n(key),Integer.MAX_VALUE):fallback;}
}
