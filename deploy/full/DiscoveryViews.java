package asap;

import java.io.IOException;
import java.util.*;
import org.apache.lucene.index.*;
import org.apache.lucene.search.*;
import static asap.Json.*;

/** Read-only extensions on the published paper snapshot. */
final class DiscoveryViews {
    static final String TIMELINE="/api/v1/discovery/timeline";
    static final String GALAXY="/api/v1/discovery/galaxy";

    static String validate(String path,Map<String,List<String>> query){
        boolean timeline=path.equals(TIMELINE);
        if(!timeline&&!path.equals(GALAXY))throw ApiError.missing();
        String name=timeline?"q":"id";
        if(timeline&&query.isEmpty())return "";
        if(query.size()!=1||!query.containsKey(name)||query.get(name).size()!=1)
            throw ApiError.of(40001,"Unexpected discovery parameters.");
        String value=query.get(name).get(0).strip();
        if(timeline){
            if(value.length()>200||(!value.isEmpty()&&value.codePoints().noneMatch(Character::isLetterOrDigit)))
                throw ApiError.of(40001,"Enter a topic up to 200 characters.");
        }else if(!value.matches("[A-Za-z0-9_.:-]{1,256}")||value.equals(".")||value.equals(".."))
            throw ApiError.of(40001,"Invalid paper identifier.");
        return value;
    }

    // Smooth slider interaction needs one histogram, never one search per year.
    // Use the same publication year bounds as the search API.
    private static final class Years extends SimpleCollector {
        final int[] counts=new int[1101];
        int total;
        NumericDocValues years;
        public ScoreMode scoreMode(){return ScoreMode.COMPLETE_NO_SCORES;}
        protected void doSetNextReader(LeafReaderContext leaf)throws IOException{
            years=DocValues.getNumeric(leaf.reader(),"year");
        }
        public void collect(int doc)throws IOException{
            total++;
            if(!years.advanceExact(doc))return;
            long y=years.longValue();
            if(y>=1000&&y<=2100)counts[(int)y-1000]++;
        }
    }
    static D timeline(Archive archive,IndexSearcher searcher,String text)throws IOException{
        var byYear=new ArrayList<D>();
        int total;
        if(text.isEmpty()){
            total=Math.toIntExact(archive.global.types[0].count);
            archive.global.types[0].years.forEach((year,count)->{
                if(year>=1000&&year<=2100)byYear.add(d("year",year,"count",count));
            });
        }else{
            var years=searcher.search(archive.query(d("q",text,"types",List.of("PAPER"))),new CollectorManager<Years,Years>(){
                public Years newCollector(){return new Years();}
                public Years reduce(Collection<Years> parts){
                    var result=new Years();
                    for(var part:parts){
                        result.total+=part.total;
                        for(int i=0;i<part.counts.length;i++)result.counts[i]+=part.counts[i];
                    }
                    return result;
                }
            });
            total=years.total;
            for(int i=0;i<years.counts.length;i++)if(years.counts[i]>0)
                byYear.add(d("year",1000+i,"count",years.counts[i]));
        }
        return d("byYear",byYear,"total",total,"asOf",archive.stamp.s("asOf"),
            "dataVersion",archive.stamp.s("dataVersion"));
    }

    private static final Set<String> STOP=Set.of("the","and","for","from","using","with","into","that","this","based","via","study");
    private record Keyword(Term term,int frequency){}
    // Read a bounded sample from the rarest shared title postings. Even ubiquitous words
    // must not trigger scoring of millions of papers. Only shortlisted rows are decoded.
    private static D neighbors(Archive archive,D paper)throws IOException{
        var terms=new ArrayList<Keyword>();
        for(String word:archive.tokens(paper.s("title"))){
            if(word.length()<2||STOP.contains(word)||word.codePoints().noneMatch(Character::isLetter))continue;
            Term term=new Term("title",word);
            int frequency=archive.reader.docFreq(term);
            if(frequency>1)terms.add(new Keyword(term,frequency));
            if(terms.size()==16)break;
        }
        terms.sort(Comparator.comparingInt(Keyword::frequency));
        var live=MultiBits.getLiveDocs(archive.reader);
        var ids=new LinkedHashSet<Integer>();
        int k=Math.min(terms.size(),6);
        for(int i=0;i<k;i++){
            var postings=MultiTerms.getTermPostingsEnum(archive.reader,"title",terms.get(i).term().bytes(),PostingsEnum.NONE);
            if(postings==null)continue;
            int quota=(65-ids.size()+k-i-1)/(k-i);
            for(int scanned=0;scanned<128&&quota>0;scanned++){
                int doc=postings.nextDoc();
                if(doc==DocIdSetIterator.NO_MORE_DOCS)break;
                if((live==null||live.get(doc))&&ids.add(doc))quota--;
            }
        }
        var records=new ArrayList<D>();
        var fields=archive.reader.storedFields();
        for(int id:ids){
            D row=archive.get(fields,id);
            if(row.s("type").equals("PAPER")&&!row.s("achievementId").equals(paper.s("achievementId")))records.add(row);
        }
        return Recommendations.related(paper,records,Set.of(),50);
    }
    static D galaxy(Archive archive,String id)throws IOException{
        D paper=archive.find(id);
        if(!paper.s("type").equals("PAPER"))throw ApiError.missing();
        D relations=neighbors(archive,paper);
        var items=new ArrayList<D>();
        for(var row:relations.rows("items"))items.add(node(row));
        return d("center",node(Records.summary(paper)),"items",items,
            "explanations",relations.rows("explanations"),"asOf",archive.stamp.s("asOf"));
    }
    static D node(D row){
        return row.select("achievementId","type","title","year","citationCount")
            .with("fields",row.rows("fields").stream().limit(3).toList());
    }
}
