package asap;

import java.time.*;
import java.time.format.DateTimeParseException;
import java.util.*;
import static asap.Json.*;

final class Governance {
    private static final String RULE="catalog-v3";
    private static final Map<String,List<String>> SUBTYPE_FIELDS=Map.of(
        "paper",List.of("doi","publicationYear","publicationDate","journalOrConference","volume","issue","pages","keywords","citationCount"),
        "patent",List.of("patentNumber","publicationNumber","jurisdiction","applicationDate","authorizationDate","publicationDate","status"),
        "project",List.of("projectNumber","fundingSource","fundingAmount","currency","startDate","endDate","status"),
        "award",List.of("awardNumber","awardName","awardingBody","awardLevel","awardDate"));
    private static final List<String> DATE_FIELDS=List.of("publicationDate","applicationDate","authorizationDate","startDate","endDate","awardDate");
    static D publicMetadata(D row,String subtype){
        return row.o(subtype).select(SUBTYPE_FIELDS.get(subtype).toArray(String[]::new));
    }
    final Store store;
    final Records records;
    record Outcome(String action,D record,D issue,boolean indexed){}

    private final List<D> batchDirectory;
    Governance(Store store,Records records){this(store,records,null);}
    Governance(Store store,Records records,List<D> directory){
        this.store=store;this.records=records;this.batchDirectory=directory;
    }
    static boolean simulated(D row){
        return row.b("isSimulated")||row.s("isSimulated").equalsIgnoreCase("true")||row.o("source").s("name").equals("课程模拟数据");
    }
    static String compare(String text){return lower(clean(text,2000)).replaceAll("\\s+"," ");}
    private static String identifier(String raw){return compare(raw).replaceAll("\\s+","");}
    private static String doi(String text){
        String key=identifier(text).replaceFirst("^(?:doi:|https?://(?:dx\\.)?doi\\.org/)","");
        return key.matches("10\\.\\d{4,9}/\\S+")?key:"";
    }
    static String strong(D row){
        String type=row.s("type");
        return switch(type){
            case "PAPER"->key("doi",doi(row.o("paper").s("doi")));
            case "PATENT"->{
                D patent=row.o("patent");String number=identifier(patent.s("publicationNumber",patent.s("patentNumber")));
                String namespace=identifier(patent.s("jurisdiction",number.matches("[a-z]{2}.*")?number.substring(0,2):""));
                yield namespace.isBlank()?"":key("patent:"+namespace,number);
            }
            case "PROJECT"->{
                D project=row.o("project");String funder=compare(project.s("fundingSource"));
                yield funder.isBlank()?"":key("project:"+funder,identifier(project.s("projectNumber")));
            }
            case "AWARD"->{
                D award=row.o("award");String body=compare(award.s("awardingBody"));
                yield body.isBlank()?"":key("award:"+body,identifier(award.s("awardNumber")));
            }
            default->"";
        };
    }
    private static String key(String domain,String value){return value.isBlank()?"":domain+":"+value;}
    private static String keyId(D row,String value){return signature(d("type",row.s("type"),"simulated",simulated(row),"key",value));}
    private static final Set<String> TITLE_STOP_WORDS=Set.of("a","an","the","of","in","on","at","to","for","with","and","or","by","from","as","is","are");
    private static String normalizedTitleCore(String raw){
        String t=compare(raw).replaceFirst("^(?:a|an|the)\\s+","").replaceFirst("^[^\\p{L}\\p{N}\\p{IsHan}]+","");
        return t.isBlank()?compare(raw):t;
    }
    private static List<String> blockTokens(D row){
        var tokens=new LinkedHashSet<String>();
        String title=compare(row.s("title"));
        if(!title.isBlank())tokens.add("p:"+title.substring(0,Math.min(4,title.length())));
        String core=normalizedTitleCore(row.s("title"));
        if(!core.isBlank())tokens.add("c:"+core.substring(0,Math.min(4,core.length())));
        String firstWord="",longestWord="";
        for(String w:core.split("[^\\p{L}\\p{N}\\p{IsHan}]+")){
            if(w.length()<3||TITLE_STOP_WORDS.contains(w))continue;
            if(firstWord.isEmpty())firstWord=w;
            if(w.length()>longestWord.length())longestWord=w;
        }
        if(!firstWord.isEmpty())tokens.add("w1:"+firstWord.substring(0,Math.min(12,firstWord.length())));
        if(longestWord.length()>=5)tokens.add("wl:"+longestWord.substring(0,Math.min(12,longestWord.length())));
        for(String author:authorNames(row)){
            tokens.add("a:"+author.substring(0,Math.min(16,author.length())));
            break;
        }
        if(tokens.isEmpty())tokens.add("p:");
        return new ArrayList<>(tokens);
    }
    private static List<String> blocks(D row,long year){
        var out=new ArrayList<String>();
        for(String tok:blockTokens(row))out.add(keyId(row,year+":"+tok));
        return out;
    }
    private void register(D row){
        String id=row.s("achievementId"),strong=strong(row);
        if(!strong.isBlank()){
            String keyId=keyId(row,strong);D prior=store.find("catalogKeys",keyId);
            D assigned=prior==null?null:store.find("achievements",prior.s("achievementId"));
            if(!Records.visible(assigned)||!strong(assigned).equals(strong)||!keyId(assigned,strong).equals(keyId))
                store.save("catalogKeys",keyId,d("achievementId",id));
        }
        for(String block:blocks(row,Records.year(row))){
            D prior=store.find("catalogBlocks",block);
            var ids=new LinkedHashSet<>(prior==null?List.of():prior.ids("achievementIds"));
            if(ids.size()<2000&&ids.add(id))store.save("catalogBlocks",block,d("achievementIds",new ArrayList<>(ids)));
        }
    }
    void ensureKeys(){
        if(store.find("meta","governance-keys")!=null)return;
        for(D row:store.scan("achievements"))if(Records.visible(row))register(row);
        store.save("meta","governance-keys",d("at",time()));
    }
    void recordPublished(D row){if(store.find("meta","governance-keys")!=null)register(row);}
    private static Set<String> grams(String text){
        var set=new HashSet<String>();
        if(text.length()<3)set.add(text);
        else for(int i=0;i+3<=text.length();i++)set.add(text.substring(i,i+3));
        return set;
    }
    static double jaccard(String left,String right){
        String l=compare(left),r=compare(right);
        if(l.isBlank()||r.isBlank())return 0.0;
        Set<String> a=grams(l),b=grams(r);
        long same=a.stream().filter(b::contains).count();
        long union=a.size()+b.size()-same;
        return union==0?0.0:same/(double)union;
    }
    private static boolean similar(String left,String right){
        return jaccard(left,right)>=0.80;
    }
    private static Set<String> authorNames(D row){
        var out=new HashSet<String>();
        for(Object item:Json.list(row.get("authors"))){
            String n=compare(item instanceof String s?s:obj(item).s("name"));
            if(!n.isBlank())out.add(n);
        }
        return out;
    }
    private static String venue(D row){
        return switch(row.s("type")){
            case "PAPER"->row.o("paper").s("journalOrConference",row.o("source").s("name"));
            case "PATENT"->row.o("patent").s("jurisdiction",row.o("source").s("name"));
            case "PROJECT"->row.o("project").s("fundingSource",row.o("source").s("name"));
            case "AWARD"->row.o("award").s("awardingBody",row.o("source").s("name"));
            default->row.o("source").s("name");
        };
    }
    /**
     * SPEC-DEDUP-003 weighted duplicate score:
     * score = 0.40 * titleSim + 0.20 * authorOverlap + 0.15 * yearSim + 0.15 * venueSim + 0.10 * doiMatch
     */
    static D duplicateScoreDetail(D left,D right){
        double titleSim=jaccard(left.s("title"),right.s("title"));
        Set<String> la=authorNames(left),ra=authorNames(right);
        long sharedAuthors=la.stream().filter(ra::contains).count();
        long authorUnion=la.size()+ra.size()-sharedAuthors;
        double authorOverlap=authorUnion==0?0.0:sharedAuthors/(double)authorUnion;
        long ly=Records.year(left),ry=Records.year(right);
        double yearSim=ly>0&&ry>0?(ly==ry?1.0:Math.abs(ly-ry)==1?0.5:0.0):0.0;
        double venueSim=jaccard(venue(left),venue(right));
        String ls=strong(left),rs=strong(right);
        double doiMatch=!ls.isBlank()&&ls.equals(rs)?1.0:0.0;
        double score=0.40*titleSim+0.20*authorOverlap+0.15*yearSim+0.15*venueSim+0.10*doiMatch;
        double rounded=Math.round(score*10000.0)/10000.0;
        String rec=rounded>=0.92?"HIGH_CONFIDENCE_MERGE":rounded>=0.75?"MANUAL_REVIEW":"LOW_SIMILARITY";
        return d("achievementId",right.s("achievementId"),"score",rounded,
            "titleSim",Math.round(titleSim*10000.0)/10000.0,"authorOverlap",Math.round(authorOverlap*10000.0)/10000.0,
            "yearSim",yearSim,"venueSim",Math.round(venueSim*10000.0)/10000.0,"doiMatch",doiMatch,"recommendation",rec);
    }
    private List<D> scoredCandidates(D row){
        var pool=new LinkedHashSet<String>();
        long year=Records.year(row);
        for(long y:year>0?List.of(year,year-1,year+1):List.of(0L)){
            for(String blk:blocks(row,y)){
                D list=store.find("catalogBlocks",blk);
                if(list!=null)pool.addAll(list.ids("achievementIds"));
            }
        }
        String stable=strong(row),selfId=row.s("achievementId");
        var possible=store.findMany("achievements",pool);
        return pool.stream().map(possible::get)
            .filter(Records::visible)
            .filter(v->selfId.isBlank()||!v.s("achievementId").equals(selfId))
            .map(v->{
                D score=duplicateScoreDetail(row,v);
                String vs=strong(v);
                if(!stable.isBlank()&&!vs.isBlank()&&!stable.equals(vs)){
                    score=score.with("strongKeyConflict",true,"recommendation","MANUAL_REVIEW");
                }
                return score;
            })
            .filter(s->((Number)s.get("score")).doubleValue()>=0.75||((Number)s.get("titleSim")).doubleValue()>=0.80&&((Number)s.get("yearSim")).doubleValue()==1.0)
            .sorted(Comparator.<D>comparingDouble(s->((Number)s.get("score")).doubleValue()).reversed().thenComparing(s->s.s("achievementId")))
            .limit(20).toList();
    }
    static long sourceTime(D row){
        String raw=row.s("sourceUpdatedAt",row.s("updatedAt"));
        if(raw.isBlank())return 0;
        try{return Instant.parse(raw).toEpochMilli();}catch(DateTimeParseException ignored){}
        try{return OffsetDateTime.parse(raw).toInstant().toEpochMilli();}catch(DateTimeParseException ignored){}
        try{return LocalDateTime.parse(raw.replace(' ','T')).atZone(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();}
        catch(DateTimeParseException ignored){}
        try{return LocalDate.parse(raw).atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();}
        catch(DateTimeParseException ignored){return -1;}
    }
    private static Long number(Object raw){
        if(raw==null)return null;
        try{return Long.parseLong(String.valueOf(raw).strip());}catch(NumberFormatException e){return null;}
    }
    private static String date(String value){
        try{
            if(value.matches("\\d{4}")){Year.parse(value);return "YEAR";}
            if(value.matches("\\d{4}-\\d{2}")){YearMonth.parse(value);return "MONTH";}
            LocalDate.parse(value);return "DAY";
        }catch(DateTimeParseException e){return "";}
    }
    static long eventYear(D row){
        Long year=number(row.get("year"));if(year!=null&&year>0)return year;
        String type=row.s("type").toUpperCase(Locale.ROOT);
        D info=row.o(type.toLowerCase(Locale.ROOT));
        if(type.equals("PAPER")){Long paper=number(info.get("publicationYear"));if(paper!=null&&paper>0)return paper;}
        String stamp=switch(type){
            case "PAPER"->info.s("publicationDate");
            case "PATENT"->info.s("publicationDate",info.s("applicationDate"));
            case "PROJECT"->info.s("startDate");
            case "AWARD"->info.s("awardDate");
            default->"";
        };
        return date(stamp).isEmpty()?0:Long.parseLong(stamp.substring(0,4));
    }
    private D normalize(D raw,D source,List<D> warnings){
        String kind=raw.s("type").strip().toUpperCase(Locale.ROOT);
        if(!source.ids("supportedTypes").contains(kind))throw ApiError.field("type","Unsupported record type for this source.");
        String title=clean(raw.s("title"),700);
        if(title.isBlank())throw ApiError.field("title","A title is required.");
        String subtype=kind.toLowerCase(Locale.ROOT);
        D typed=publicMetadata(raw,subtype),precision=d();
        for(String key:DATE_FIELDS){
            if(!typed.containsKey(key))continue;
            String value=typed.s(key).strip(),resolution=date(value);
            typed.put(key,resolution.isEmpty()?null:value);
            if(!resolution.isEmpty())precision.put(key,resolution);
            else if(!value.isBlank())warnings.add(d("field",key,"code","INVALID_DATE","value",clean(value,40)));
        }
        if(validOrder(typed,"startDate","endDate")<0||validOrder(typed,"applicationDate","authorizationDate")<0)
            throw ApiError.field("date","The end date precedes the start date.");
        if(kind.equals("PAPER")){
            String original=typed.s("doi"),key=doi(original);
            if(!original.isBlank()&&key.isBlank())warnings.add(d("field","doi","code","INVALID_IDENTIFIER","value",clean(original,120)));
            if(typed.containsKey("doi"))typed.put("doi",key.isBlank()?null:key);
            if(typed.containsKey("citationCount")){
                Long n=number(typed.get("citationCount"));
                typed.put("citationCount",n!=null&&n>=0?n:null);
            }
            if(typed.containsKey("publicationYear"))typed.put("publicationYear",number(typed.get("publicationYear")));
        }
        long year=eventYear(raw.with("type",kind,subtype,typed));
        if(year!=0&&(year<1000||year>2100))throw ApiError.field("year","The record year is outside the supported range.");
        if(year>0&&precision.isEmpty())precision.put("year","YEAR");
        var people=new ArrayList<D>();
        for(Object value:Json.list(raw.get("authors"))){
            D a=value instanceof String s?d("name",s):obj(value);
            String name=clean(a.s("name"),150),sid=Records.scholarId(a.s("scholarId"));
            D direct=sid.isBlank()?null:store.find("scholars",sid);
            String orcid=Evidence.canonicalOrcid(a.s("orcid"));
            var matches=orcid.isBlank()?List.<D>of():store.scholarsBy(orcid,true,true);
            if(Records.visible(direct)&&!orcid.isBlank()&&(
                !direct.s("orcid").isBlank()&&!Evidence.canonicalOrcid(direct.s("orcid")).equals(orcid)||
                !matches.isEmpty()&&matches.stream().noneMatch(s->s.s("scholarId").equals(sid))))
                throw ApiError.field("authors","The supplied researcher ID and ORCID identify different people.");
            D known=Records.visible(direct)?direct:matches.size()==1?matches.get(0):null;
            if(known==null&&!name.isBlank()){
                String compared=compare(name);
                List<String> possible=store.scholarsBy(compared,false,true).stream().map(s->s.s("scholarId")).limit(20).toList();
                if(!possible.isEmpty()||!sid.isBlank()||matches.size()>1)warnings.add(d("field","authors","code","PERSON_REVIEW","value",name,"candidateIds",possible));
            }
            if(name.isBlank()&&known!=null)name=known.s("name");
            if(!name.isBlank()){
                D person=d("name",name,"scholarId",known==null?null:known.s("scholarId"));
                if(Set.of("AUTHOR","INVENTOR","PROJECT_LEADER","PROJECT_MEMBER","AWARD_RECIPIENT").contains(a.s("contributorRole")))
                    person.put("contributorRole",a.s("contributorRole"));
                if(a.b("correspondingAuthor"))person.put("correspondingAuthor",true);
                people.add(person);
            }
        }
        if(people.isEmpty())throw ApiError.field("authors","At least one contributor is required.");
        var institutions=new LinkedHashSet<String>();
        boolean sim=simulated(raw)||source.b("isSimulated");
        boolean live=!sim&&source.s("adapter").equals("openalex");
        var pending=new LinkedHashMap<String,D>();
        List<D> directory=batchDirectory;
        for(Object item:Json.list(raw.get("institutions"))){
            String ref=item instanceof String s?s:obj(item).s("institutionId",obj(item).s("name"));
            if(ref.isBlank())continue;
            String external=obj(item).s("openAlexId");
            if(live&&external.matches("I[1-9][0-9]{0,17}")){
                if(directory==null)directory=store.localInstitutions();
                List<String> verified=directory.stream().filter(i->external.equals(i.s("openAlexId")))
                    .map(i->i.s("institutionId")).distinct().limit(2).toList();
                String id="OA-"+external;
                if(verified.size()==1){institutions.add(verified.get(0));continue;}
                D known=store.find("institutions",id);
                String label=clean(obj(item).s("name"),150);
                if(verified.size()>1||label.isBlank()||known!=null&&!external.equals(known.s("openAlexId"))){
                    warnings.add(d("field","institutions","code","INSTITUTION_REVIEW","value",label,"candidateIds",verified));
                    continue;
                }
                if(known==null)pending.putIfAbsent(id,d("institutionId",id,"name",label,"openAlexId",external));
                institutions.add(id);
                continue;
            }
            D exact=store.find("institutions",ref);
            if(exact!=null){institutions.add(ref);continue;}
            if(directory==null)directory=store.localInstitutions();
            String label=compare(ref);
            var matches=directory.stream().filter(i->compare(i.s("name")).equals(label)||
                i.ids("aliases").stream().anyMatch(a->compare(a).equals(label))||
                i.rows("historicalAliases").stream().anyMatch(a->compare(a.s("name")).equals(label)&&year>0&&
                    (a.n("fromYear")==0||year>=a.n("fromYear"))&&(a.n("toYear")==0||year<=a.n("toYear")))).toList();
            if(matches.size()==1)institutions.add(matches.get(0).s("institutionId"));
            else if(!ref.isBlank())warnings.add(d("field","institutions","code","INSTITUTION_REVIEW","value",clean(ref,150),
                "candidateIds",matches.stream().map(i->i.s("institutionId")).limit(20).toList()));
        }
        List<D> fields=records.refs("fields","fieldId",raw.get("fields"));
        if(fields.stream().allMatch(f->f.s("fieldId").equals("F-OTHER")))warnings.add(d("field","fields","code","UNCLASSIFIED"));
        D original=raw.o("source");
        return d("type",kind,"title",title,"year",year==0?null:year,"datePrecision",precision,"authors",people,"institutions",new ArrayList<>(institutions),
            "_pendingInstitutions",List.copyOf(pending.values()),
            "fields",fields.isEmpty()&&store.find("fields","F-OTHER")!=null?List.of("F-OTHER"):fields,"abstractText",clean(raw.s("abstractText"),10000),
            "source",d("name",clean(original.s("name",source.s("name")),100),"recordUrl",https(original.s("recordUrl")),"collectedAt",time()),
            "isSimulated",sim,subtype,typed);
    }
    private static int validOrder(D row,String start,String end){
        String a=row.s(start),b=row.s(end);
        return a.length()==10&&b.length()==10?b.compareTo(a):0;
    }
    private static String bindingKey(String source,String external,boolean sim){return signature(d("source",source,"id",external,"simulated",sim));}
    private static Outcome issue(String code,String reason,List<String> candidates){
        return new Outcome("QUARANTINED",null,d("issueType",code,"reason",reason,"candidateAchievementIds",candidates),false);
    }

    // A bound review edits the current record. The original sample is evidence, not a new
    // source revision: don't replace the preferred source, digest or watermark with it.
    private Outcome correctExisting(D before,D source,D correction,String actor){
        String id=before.s("achievementId"),kind=before.s("type"),subtype=lower(kind);
        try{
            D patch=Records.reviewPatch(correction,kind);
            if(kind.equals("PAPER"))patch=Records.paperYearPatch(patch,before);
            D normalized=normalize(Records.mergePatch(before,patch),source,new ArrayList<>());
            D fixed=d();
            patch.forEach((key,value)->{
                if(normalized.containsKey(key))fixed.put(key,value instanceof Map<?,?>?
                    normalized.o(key).select(obj(value).keySet().toArray(String[]::new)):normalized.get(key));
            });
            if(DATE_FIELDS.stream().anyMatch(patch.o(subtype)::containsKey))
                fixed.put("datePrecision",normalized.o("datePrecision"));
            var saved=records.publishReviewed(fixed,id,actor,"");
            records.protectReview(id,patch);
            return new Outcome(saved.changed()?"UPDATED":"UNCHANGED",saved.record(),null,saved.changed());
        }catch(ApiError e){
            if(e.status()>=500)throw e;
            return issue(e.status()==409?"STRONG_KEY_CONFLICT":"VALIDATION",e.getMessage(),List.of());
        }
    }

    Outcome process(D raw,D source,String rawRef,String actor,String decision,String target,String priorTarget,D correction){
        String sourceId=source.s("sourceId"),external=clean(raw.s("sourceIdentifier"),240);
        if(external.isBlank())return issue("VALIDATION","A stable sourceIdentifier is required.",List.of());
        long stamp=sourceTime(raw);
        if(stamp<0)return issue("VALIDATION","Invalid source update date.",List.of());
        D input;var warnings=new ArrayList<D>();
        try{
            // A quarantined sample may still contain the old year in the other field.
            if(decision.equals("CORRECT")&&raw.s("type").strip().equalsIgnoreCase("PAPER"))
                raw=Records.mergePatch(raw,Records.paperYearPatch(correction));
            input=normalize(raw,source,warnings);
        }catch(ApiError error){if(error.status()>=500)throw error;return issue("VALIDATION",error.getMessage(),List.of());}
        boolean sim=simulated(input);String binding=bindingKey(sourceId,external,sim);
        D previous=store.find("sourceIdentity",binding);
        if(previous==null){
            D legacy=store.find("sourceIdentity",sha(sourceId+"|"+external));
            if(legacy!=null&&Records.visible(store.find("achievements",legacy.s("achievementId")))&&
                simulated(store.require("achievements",legacy.s("achievementId")))==sim)previous=legacy;
        }
        String digest=signature(raw),oldId=previous==null?"":previous.s("achievementId");
        long oldStamp=previous==null?0:previous.n("sourceVersion");
        if(decision.equals("CORRECT")){
            if(!priorTarget.isBlank()&&!priorTarget.equals(oldId))
                return issue("STALE_DECISION","The source binding changed before correction.",List.of());
            if(!oldId.isBlank()){
                D current=store.find("achievements",oldId);
                if(!Records.visible(current)||!current.s("type").equals(input.s("type"))||simulated(current)!=sim)
                    return issue("IDENTITY_CONFLICT","The target type or data scope changed.",List.of());
                var result=correctExisting(current,source,correction,actor);
                if(result.record()!=null)
                    observe(binding,digest,source,external,rawRef,stamp,sim,warnings,oldId,result.action(),input.o("source").s("recordUrl"));
                return result;
            }
        }
        if(decision.isBlank()&&previous!=null&&(previous.s("digest").equals(digest)||
            oldStamp>0&&(stamp==0||stamp<oldStamp))){
            observe(binding,digest,source,external,rawRef,stamp,sim,warnings,oldId,stamp<oldStamp?"STALE":"UNCHANGED",input.o("source").s("recordUrl"));
            return new Outcome(stamp<oldStamp?"STALE":"UNCHANGED",null,null,false);
        }
        if(decision.equals("SPLIT")&&(oldId.isBlank()||!oldId.equals(priorTarget)))
            return issue("STALE_DECISION","The source binding changed before the split.",List.of());
        String strong=strong(input),existing=oldId;
        if(decision.equals("SPLIT")||decision.equals("KEEP_SEPARATE"))existing="";
        if(decision.equals("LINK"))existing=target;
        D strongMatch=strong.isBlank()?null:store.find("catalogKeys",keyId(input,strong));
        if(strongMatch!=null){
            String candidate=strongMatch.s("achievementId");
            D record=store.find("achievements",candidate);
            if(Records.visible(record)&&strong(record).equals(strong)){
                if(!existing.isBlank()&&!candidate.equals(existing)||decision.equals("SPLIT")||decision.equals("KEEP_SEPARATE"))
                    return issue("STRONG_KEY_CONFLICT","The normalized identifier is already assigned to another record.",List.of(candidate));
                existing=candidate;
            }
        }
        if(existing.isBlank()&&decision.isBlank()){
            List<D> possible=scoredCandidates(input);
            if(!possible.isEmpty()){
                List<String> ids=possible.stream().map(c->c.s("achievementId")).toList();
                return new Outcome("QUARANTINED",null,d("issueType","DUPLICATE_REVIEW",
                    "reason","Possible duplicates require a manual decision.",
                    "candidateAchievementIds",ids,"candidateScores",possible),false);
            }
        }
        D before=existing.isBlank()?null:store.find("achievements",existing);
        if(!existing.isBlank()&&(!Records.visible(before)||!before.s("type").equals(input.s("type"))||simulated(before)!=sim))
            return issue("IDENTITY_CONFLICT","The source and target must have the same type and data scope.",List.of(existing));
        if(before!=null&&decision.isBlank()&&oldId.isBlank()&&!similar(input.s("title"),before.s("title")))
            return issue("STRONG_KEY_CONFLICT","The identifier matches but the titles disagree.",List.of(existing));
        // A second source confirms an existing record; it must not replace its preferred metadata.
        boolean linked=before!=null&&(oldId.isBlank()||decision.equals("LINK")||
            decision.isBlank()&&previous!=null&&Boolean.FALSE.equals(previous.get("preferred")));
        Records.Published saved;
        if(linked)saved=new Records.Published(before,false);
        else try{
            D overrides=before==null?d():before.o("_overrides");
            if(input.s("type").equals("PAPER"))overrides=Records.paperYearPatch(overrides);
            D effective=Records.mergePatch(input,overrides);
            for(D institution:input.rows("_pendingInstitutions")){
                String id=institution.s("institutionId");
                if(effective.ids("institutions").contains(id))store.save("institutions",id,institution);
            }
            if(before!=null&&source.s("adapter").equals("openalex")){
                if(!raw.containsKey("abstractText"))effective.put("abstractText",before.get("abstractText"));
                if(effective.o("paper").get("citationCount")==null&&before.o("paper").get("citationCount")!=null)
                    effective.put("paper",effective.o("paper").with("citationCount",before.o("paper").get("citationCount")));
            }
            saved=records.publishGoverned(effective.with("_analyticsSourceId",sourceId,"_analyticsSourceRule",RULE),
                before==null?null:existing,actor);
        }catch(ApiError e){if(e.status()>=500)throw e;return issue("VALIDATION",e.getMessage(),List.of());}
        String id=saved.record().s("achievementId");
        if(!linked&&decision.equals("CORRECT"))records.protectReview(id,correction);
        register(saved.record());
        String action=before==null?"INSERTED":linked?"LINKED":saved.changed()?"UPDATED":"UNCHANGED";
        store.save("sourceIdentity",binding,d("achievementId",id,"sourceId",sourceId,"sourceIdentifier",external,
            "sourceVersion",Math.max(stamp,oldStamp),"digest",digest,"ruleVersion",RULE,"isSimulated",sim,
            "preferred",before==null||!linked&&(previous==null||!Boolean.FALSE.equals(previous.get("preferred")))));
        observe(binding,digest,source,external,rawRef,stamp,sim,warnings,id,action,input.o("source").s("recordUrl"));
        D review=warnings.stream().anyMatch(w->Set.of("PERSON_REVIEW","INSTITUTION_REVIEW","UNCLASSIFIED").contains(w.s("code")))&&decision.isBlank()?
            d("issueType","ENTITY_REVIEW","reason","Review unresolved contributors, institutions or classification.","warnings",warnings):null;
        return new Outcome(action,saved.record(),review,saved.changed());
    }
    private void observe(String binding,String digest,D source,String external,String rawRef,long stamp,boolean sim,List<D> problems,String id,String action,String url){
        String key=signature(d("key",binding,"digest",digest,"rule",RULE,"license",source.s("licenseSummary"),"action",action,"id",id));
        if(store.find("sourceObservations",key)==null)store.save("sourceObservations",key,d("sourceId",source.s("sourceId"),"sourceIdentifier",external,
            "sourceRecordKey",binding,"achievementId",id,"sourceVersion",stamp,"capturedAt",time(),"rawRef",rawRef,"rawDigest",digest,
            "license",source.s("licenseSummary"),"isSimulated",sim,"ruleVersion",RULE,"warnings",problems,"result",action,"recordUrl",url.isBlank()?null:url));
    }
}
