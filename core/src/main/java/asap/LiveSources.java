package asap;

import java.io.IOException;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import static asap.Json.*;

final class LiveSources {
    static final Map<String,String> ENDPOINTS=Map.of("openalex","https://api.openalex.org/works","dblp","https://api.dblp.org/v1/search/publ/api");
    record Page(List<D> rows,String cursor,boolean finished,boolean truncated,D observation){}
    static final class Failure extends RuntimeException{
        final String code;final D observation;final long waitSeconds;
        Failure(String code,String message,D observation,long waitSeconds){super(message);this.code=code;this.observation=observation;this.waitSeconds=waitSeconds;}
    }
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();
    private final Settings settings;
    LiveSources(Settings settings){this.settings=settings;}
    static Failure fail(String code,String message){return new Failure(code,message,null,0);}
    private static String enc(String value){return URLEncoder.encode(value,StandardCharsets.UTF_8);}
    static long retrySeconds(String header){
        try{long n=Long.parseLong(header);if(n>0)return Math.min(n,86400);}catch(NumberFormatException ignored){}
        try{return Math.min(86400,Math.max(1,ZonedDateTime.parse(header,DateTimeFormatter.RFC_1123_DATE_TIME).toEpochSecond()-Auth.epoch()));}
        catch(RuntimeException e){return 5;}
    }
    private int liveLimit(){
        try{return Math.min(1000,Math.max(1,Integer.parseInt(Settings.get("ASAP_LIVE_MAX_RECORDS","3"))));}
        catch(NumberFormatException e){throw fail("SOURCE_NOT_APPROVED","Invalid deployment record limit.");}
    }
    Page fetch(D task,D source,D watermark){
        String adapter=source.s("adapter"),base=ENDPOINTS.get(adapter);
        if(!settings.liveSources()||base==null)throw fail("SOURCE_NOT_APPROVED","Live source is not approved.");
        boolean openalex=adapter.equals("openalex");
        int max=liveLimit(),fetched=(int)task.n("fetchedCount"),size=Math.min(25,max-fetched);
        if(size<=0)return new Page(List.of(),"",true,true,null);
        String cursor=task.s("nextCursor","*");
        int baseOffset=0;
        if(watermark!=null&&watermark.b("hasBacklog")){
            if(openalex&&task.n("fetchBatches")==0&&(cursor.isBlank()||cursor.equals("*"))&&!watermark.s("resumeCursor").isBlank())
                cursor=watermark.s("resumeCursor");
            if(!openalex)baseOffset=(int)Math.max(0,watermark.n("resumeOffset"));
        }
        int dblpOffset=baseOffset+fetched;
        String keyword=task.s("liveQuery",Settings.get("ASAP_LIVE_QUERY","knowledge graphs")).strip();
        if(keyword.isEmpty()||keyword.length()>100)throw fail("SOURCE_NOT_APPROVED","Configure a bounded source query.");
        D scope=task.o("scope");
        String filters="type:article";
        if(scope.n("yearFrom")>0||scope.n("yearTo")>0)filters+=",publication_year:"+
            (scope.n("yearFrom")==0?"1000":scope.s("yearFrom"))+"-"+(scope.n("yearTo")==0?"2100":scope.s("yearTo"));
        String apiKey=Settings.get("ASAP_OPENALEX_API_KEY","");
        if(openalex&&task.s("mode").equals("INCREMENTAL")&&watermark!=null&&watermark.n("sourceWatermark")>0&&
           Settings.on("ASAP_OPENALEX_SYNC_FILTER",false)){
            if(apiKey.isBlank())throw fail("SOURCE_NOT_APPROVED","OpenAlex update filters require an entitled API key.");
            filters+=",from_updated_date:"+Instant.ofEpochMilli(watermark.n("sourceWatermark")).atZone(ZoneOffset.UTC).toLocalDate().minusDays(7);
        }
        boolean abstracts=openalex&&Settings.on("ASAP_OPENALEX_ABSTRACTS",false);
        String query=openalex?"?search="+enc(keyword)+"&filter="+enc(filters)+"&per_page="+size+"&cursor="+enc(cursor.isBlank()?"*":cursor)+
            "&select=id,doi,display_name,publication_year,publication_date,updated_date,authorships,primary_location,cited_by_count,topics,concepts,keywords"+
            (abstracts?",abstract_inverted_index":"")+
            (apiKey.isBlank()?"":"&api_key="+enc(apiKey)):"?q="+enc(keyword)+"&format=json&h="+size+"&c=0&f="+dblpOffset;
        long began=System.currentTimeMillis();
        try{
            var res=http.send(HttpRequest.newBuilder(URI.create(base+query)).timeout(Duration.ofSeconds(15)).header("Accept","application/json")
                .header("User-Agent","ScholarArchivePlanC/1.1").build(),HttpResponse.BodyHandlers.ofInputStream());
            try(var in=res.body()){
                String content=res.headers().firstValue("Content-Type").orElse("").split(";",2)[0].trim().toLowerCase(Locale.ROOT);
                D observation=d("httpStatus",res.statusCode(),"contentType",content.matches("[a-z0-9.+-]{1,48}/[a-z0-9.+-]{1,48}")?content:null,
                    "elapsedMs",System.currentTimeMillis()-began);
                if(res.statusCode()==429||res.statusCode()>=500)throw new Failure(res.statusCode()==429?"SOURCE_RATE_LIMIT":"SOURCE_UNAVAILABLE",
                    "Source is temporarily unavailable.",observation,retrySeconds(res.headers().firstValue("Retry-After").orElse("")));
                if(res.statusCode()!=200)throw new Failure("SOURCE_HTTP","Upstream returned HTTP "+res.statusCode()+". Check authorization and source limits.",observation,0);
                if(!content.equals("application/json"))throw new Failure("SOURCE_FORMAT","The approved endpoint did not return JSON.",observation,0);
                byte[] bytes=in.readNBytes(2*1024*1024+1);
                if(bytes.length>2*1024*1024)throw new Failure("SOURCE_FORMAT","The metadata response exceeds the page size limit.",observation,0);
                D root;
                try{root=Json.read(bytes);}catch(ApiError e){throw new Failure("SOURCE_FORMAT","The source returned invalid JSON metadata.",observation,0);}
                List<D> rows;
                String next;
                if(openalex){
                    if(!(root.get("results") instanceof List<?>))throw new Failure("SOURCE_FORMAT","Unexpected OpenAlex response.",observation,0);
                    rows=root.rows("results").stream().limit(size).map(r->openAlex(r,abstracts)).toList();
                    next=root.o("meta").s("next_cursor");
                    if(!next.isBlank()&&next.equals(cursor))throw new Failure("SOURCE_FORMAT","OpenAlex repeated its cursor.",observation,0);
                }else{
                    D hits=root.o("result").o("hits");
                    if(hits.isEmpty())throw new Failure("SOURCE_FORMAT","Unexpected DBLP response.",observation,0);
                    Object payload=hits.get("hit");
                    rows=(payload instanceof List<?> list?list:payload==null?List.of():List.of(payload)).stream()
                        .filter(Map.class::isInstance).map(Json::obj).limit(size).map(LiveSources::dblp).toList();
                    next=rows.size()<size?"":Integer.toString(dblpOffset+rows.size());
                }
                boolean end=next.isBlank()||rows.isEmpty(),truncated=!end&&fetched+rows.size()>=max;
                return new Page(rows,next,end||truncated,truncated,observation);
            }
        }catch(InterruptedException e){
            Thread.currentThread().interrupt();throw fail("SOURCE_UNREACHABLE","Source request interrupted.");
        }catch(IOException e){throw new Failure("SOURCE_UNREACHABLE","Could not reach the approved source.",null,5);}
    }
    private static final Map<String,List<String>> DISCIPLINE_RULES=new LinkedHashMap<>();
    static {
        DISCIPLINE_RULES.put("F0812",List.of("computer science","artificial intelligence","machine learning","deep learning","knowledge graph","database",
            "information retrieval","software engineering","distributed system","natural language","computer vision","algorithm","cybersecurity","operating system","compiler","data mining"));
        DISCIPLINE_RULES.put("F0830",List.of("environmental","ecology","climate","carbon","pollution","wastewater","sustainability","atmosphere","hydrology","air quality","soil"));
        DISCIPLINE_RULES.put("F0810",List.of("communication","wireless","5g","6g","signal processing","telecommunication","optical network","antenna","radar"));
        DISCIPLINE_RULES.put("F0811",List.of("control theory","robotics","automation","autonomous","control system","cybernetics","navigation"));
        DISCIPLINE_RULES.put("F0809",List.of("semiconductor","microelectronics","integrated circuit","vlsi","photonics","optoelectronics","electronic"));
        DISCIPLINE_RULES.put("F0701",List.of("mathematics","algebra","topology","geometry","probability","statistics","differential equation","number theory"));
        DISCIPLINE_RULES.put("F0702",List.of("physics","quantum","optics","condensed matter","particle physics","astrophysics","thermodynamics"));
        DISCIPLINE_RULES.put("F0710",List.of("biology","genomics","genetics","molecular","neuroscience","bioinformatics","cell biology","ecology"));
        DISCIPLINE_RULES.put("F1001",List.of("medicine","clinical","oncology","cardiology","immunology","pharmacology","medical","disease","epidemiology"));
        DISCIPLINE_RULES.put("F0202",List.of("economics","finance","macroeconomics","econometrics","monetary","market","trade"));
    }
    static List<String> mapFields(String title,List<String> topicsAndConcepts,List<String> keywords){
        var corpus=new StringBuilder(lower(title));
        for(String s:topicsAndConcepts)corpus.append(' ').append(lower(s));
        for(String s:keywords)corpus.append(' ').append(lower(s));
        String text=corpus.toString();
        var matched=new LinkedHashSet<String>();
        for(var entry:DISCIPLINE_RULES.entrySet()){
            for(String term:entry.getValue()){
                if(text.contains(term)){matched.add(entry.getKey());break;}
            }
        }
        return matched.isEmpty()?List.of("F-OTHER"):new ArrayList<>(matched);
    }
    // Only a contiguous, unambiguous, bounded position map can yield a public abstract.
    static String abstractText(D index){
        if(index.isEmpty()||index.size()>5000)return "";
        int count=0,length=0;
        var words=new HashMap<Integer,String>();
        for(var entry:index.entrySet()){
            String token=entry.getKey();
            if(token.isBlank()||!(entry.getValue() instanceof List<?> positions)||positions.isEmpty())return "";
            for(Object value:positions){
                if(!(value instanceof Integer i)||i<0||i>=5000||words.put(i,token)!=null)return "";
                length+=token.length()+(count==0?0:1);
                if(length>10000)return "";
                count++;
            }
        }
        StringJoiner text=new StringJoiner(" ");
        for(int i=0;i<count;i++){
            if(!words.containsKey(i))return "";
            text.add(words.get(i));
        }
        return text.toString();
    }
    static D openAlex(D row){return openAlex(row,false);}
    static D openAlex(D row,boolean abstracts){
        String key=row.s("id").replaceFirst("^https://openalex\\.org/","");
        var authors=new ArrayList<D>();
        var institutions=new LinkedHashSet<Object>();
        for(D credit:row.rows("authorships").stream().limit(80).toList()){
            D a=credit.o("author");
            D person=d("name",a.s("display_name"),"orcid",a.get("orcid"));
            if(credit.b("is_corresponding"))person.put("correspondingAuthor",true);
            String author=a.s("id").replaceFirst("^https://openalex\\.org/","");
            if(author.matches("A[1-9][0-9]{0,17}"))person.put("openAlexId",author);
            authors.add(person);
            for(D i:credit.rows("institutions")){
                if(institutions.size()>=80)break;
                String name=clean(i.s("display_name"),150);
                if(name.isBlank())continue;
                String id=i.s("id").replaceFirst("^https://openalex\\.org/","");
                institutions.add(id.matches("I[1-9][0-9]{0,17}")?d("openAlexId",id,"name",name):name);
            }
        }
        var labels=new ArrayList<String>();
        for(D t:row.rows("topics")){
            if(!t.s("display_name").isBlank())labels.add(t.s("display_name"));
            if(!t.o("subfield").s("display_name").isBlank())labels.add(t.o("subfield").s("display_name"));
            if(!t.o("field").s("display_name").isBlank())labels.add(t.o("field").s("display_name"));
        }
        for(D c:row.rows("concepts"))if(!c.s("display_name").isBlank())labels.add(c.s("display_name"));
        var kws=row.rows("keywords").stream().map(k->k.s("display_name")).filter(s->!s.isBlank()).distinct().limit(20).toList();
        List<String> mapped=mapFields(row.s("display_name"),labels,kws);
        D paper=d("doi",row.get("doi"),"publicationYear",row.n("publication_year"),
            "publicationDate",row.get("publication_date"),"citationCount",row.get("cited_by_count"),
            "journalOrConference",row.o("primary_location").o("source").get("display_name"));
        if(!kws.isEmpty())paper.put("keywords",kws);
        D work=d("sourceIdentifier",key,"type","PAPER","title",row.s("display_name"),"year",row.n("publication_year"),"sourceUpdatedAt",row.get("updated_date"),
            "authors",authors,"institutions",List.copyOf(institutions),"fields",mapped,"paper",paper,
            "source",d("name","OpenAlex","recordUrl",key.matches("W\\d+")?"https://openalex.org/"+key:null));
        if(abstracts){
            String text=abstractText(row.o("abstract_inverted_index"));
            if(!text.isEmpty())work.put("abstractText",text);
        }
        return work;
    }
    static D dblp(D hit){
        D info=hit.o("info");Object raw=info.o("authors").get("author");
        List<?> authors=raw instanceof List<?> a?a:raw==null?List.of():List.of(raw);
        List<String> mapped=mapFields(info.s("title"),List.of(info.s("venue")),List.of());
        return d("sourceIdentifier",info.s("key"),"type","PAPER","title",info.s("title"),"year",info.s("year"),
            "authors",authors.stream().map(a->a instanceof String s?s:obj(a).s("text")).filter(a->!a.isBlank()).limit(80).toList(),
            "fields",mapped,"paper",d("doi",info.get("doi"),"publicationYear",info.s("year"),"journalOrConference",info.get("venue")),
            "source",d("name","DBLP","recordUrl",https(info.s("url"))));
    }
}
