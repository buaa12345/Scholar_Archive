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
        var order=Comparator.comparingDouble(Match::score).reversed().thenComparing(m->m.record.s("achievementId"));
        var matches=new PriorityQueue<Match>(order.reversed());
        for(D row:publicRows){
            if(row.s("achievementId").equals(origin.s("achievementId")))continue;
            Features candidate=features(row,publicScholars);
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
        return d("items",items,"explanations",explanations,"algorithmVersion","related-content-1");
    }
}
