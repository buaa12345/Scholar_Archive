package asap;

import java.util.*;
import java.util.regex.Pattern;
import static asap.Json.*;

final class Recommendations {
    private static final Pattern WORD = Pattern.compile("\\p{IsHan}+|[\\p{L}\\p{N}&&[^\\p{IsHan}]]+");
    private static final Set<String> STOP_WORDS = Set.of("a","an","the","and","of","to","in","on","by","for","with","from","is","are");
    private record Features(Map<String,Double> terms,double magnitude,Set<String> authors,Set<String> fields){}
    private record Match(D record,double score,List<String> reasons){}

    private static void addTerms(Map<String,Double> terms,String input,double weight){
        var matcher=WORD.matcher(lower(input));
        while(matcher.find()){
            String word=matcher.group();
            if(STOP_WORDS.contains(word))continue;
            if(Character.UnicodeScript.of(word.codePointAt(0))==Character.UnicodeScript.HAN){
                int[] chars=word.codePoints().toArray();
                if(chars.length==1)terms.merge(word,weight,Double::sum);
                for(int i=0;i+1<chars.length;i++)terms.merge(new String(chars,i,2),weight,Double::sum);
            }else if(word.length()>1)terms.merge(word,weight,Double::sum);
        }
    }

    private static Features features(D row,Set<String> publicScholars){
        Map<String,Double> terms=new TreeMap<>();
        addTerms(terms,row.s("title"),2);
        addTerms(terms,row.s("abstractText"),1);
        for(String keyword:Analytics.keywords(row))addTerms(terms,keyword,3);
        terms.replaceAll((term,count)->Math.log1p(count));
        double norm=Math.sqrt(terms.values().stream().mapToDouble(w->w*w).sum());
        Set<String> authors=Analytics.authors(row);
        authors.retainAll(publicScholars);
        Set<String> fields=new TreeSet<>();
        for(D item:row.rows("fields"))if(!item.s("fieldId").isBlank())fields.add(item.s("fieldId"));
        return new Features(terms,norm,authors,fields);
    }

    private static double cosine(Features a,Features b){
        if(a.magnitude==0||b.magnitude==0)return 0;
        return Math.min(1,a.terms.entrySet().stream().mapToDouble(e->e.getValue()*b.terms.getOrDefault(e.getKey(),0.0)).sum()/(a.magnitude*b.magnitude));
    }

    private static double overlap(Set<String> a,Set<String> b){
        long intersection=a.stream().filter(b::contains).count();
        return intersection==0?0:intersection/(double)(a.size()+b.size()-intersection);
    }

    static D related(D origin,Iterable<D> publicRows,Set<String> publicScholars,long limit){
        Features base=features(origin,publicScholars);
        return relatedWithFeatures(origin,base,publicRows,null,publicScholars,limit);
    }

    static Map<String,D> precomputeTopK(Iterable<D> publicRows,Set<String> publicScholars,int topK){
        int k=Math.max(1,topK);
        var rows=new ArrayList<D>();
        var featureMap=new HashMap<String,Features>();
        for(D row:publicRows){
            if(row.b("isWithdrawn"))continue;
            rows.add(row);
            featureMap.put(row.s("achievementId"),features(row,publicScholars));
        }
        var precomputed=new LinkedHashMap<String,D>();
        for(D origin:rows){
            String id=origin.s("achievementId");
            precomputed.put(id,relatedWithFeatures(origin,featureMap.get(id),rows,featureMap,publicScholars,k));
        }
        return precomputed;
    }

    static D slice(D full,long limit){
        int max=(int)Math.max(1,limit);
        List<D> items=full.rows("items"),explanations=full.rows("explanations");
        if(items.size()<=max)return full;
        return full.with("items",items.subList(0,max),"explanations",explanations.subList(0,Math.min(max,explanations.size())));
    }

    private static D relatedWithFeatures(D origin,Features base,Iterable<D> publicRows,Map<String,Features> preExtracted,Set<String> publicScholars,long limit){
        var order=Comparator.comparingDouble(Match::score).reversed().thenComparing(m->m.record.s("achievementId"));
        var matches=new PriorityQueue<Match>(order.reversed());
        String originId=origin.s("achievementId");
        for(D row:publicRows){
            String cid=row.s("achievementId");
            if(cid.equals(originId)||row.b("isWithdrawn"))continue;
            Features candidate=preExtracted!=null?preExtracted.get(cid):features(row,publicScholars);
            if(candidate==null)candidate=features(row,publicScholars);
            double content=cosine(base,candidate),authors=overlap(base.authors,candidate.authors),fields=overlap(base.fields,candidate.fields);
            List<String> reasons=new ArrayList<>();
            if(content>0)reasons.add("CONTENT_SIMILARITY");
            if(authors>0)reasons.add("SHARED_CONTRIBUTORS");
            if(fields>0)reasons.add("SHARED_FIELDS");
            if(reasons.isEmpty())continue;
            double citations=row.s("type").equals("PAPER")?Math.max(0,row.o("paper").n("citationCount")):0;
            double popularity=Math.min(1,Math.log1p(citations)/Math.log1p(1000));
            matches.add(new Match(row,.82*content+.11*authors+.05*fields+.02*popularity,List.copyOf(reasons)));
            if(matches.size()>limit)matches.poll();
        }
        var ranked=matches.stream().sorted(order).toList();
        var items=ranked.stream().map(m->Records.summary(m.record)).toList();
        var explanations=ranked.stream().map(m->d("achievementId",m.record.s("achievementId"),"reasons",m.reasons)).toList();
        D result=d("items",items,"explanations",explanations,"algorithmVersion","related-content-1");
        if(preExtracted==null)return result;
        return result.with("algorithmVersion","related-content-2","precomputedTopK",limit);
    }
}
