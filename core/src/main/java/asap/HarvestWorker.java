package asap;

import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import static asap.Json.*;

public final class HarvestWorker{
    static final Map<String,String> ENDPOINTS=Map.of("openalex","https://api.openalex.org/works","dblp","https://dblp.org/search/publ/api");
    static final int LIMIT=3;
    final Harvest harvest;
    final Store store;
    final Records records;
    final Index index;
    final ObjectsStore objects;
    final Changes changes;
    final Settings settings;
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();
    static final class SourceProblem extends RuntimeException{
        final String code; final D observation; final long seconds;
        SourceProblem(String code,String message,D observation,long seconds){super(message);this.code=code;this.observation=observation;this.seconds=seconds;}
    }
    HarvestWorker(Harvest h,Records records,Index index,Changes changes){
        this.harvest=h;this.records=records;this.index=index;this.changes=changes;store=h.store;objects=h.objects;settings=h.settings;
    }
    private boolean forJob(D t){return settings.jobId().isBlank()||settings.jobId().equals(t.s("taskId"));}
    private static SourceProblem problem(String code,String message){return new SourceProblem(code,message,null,0);}
    private static List<D> asRows(Object raw){
        if(raw instanceof List<?> l)return l.stream().filter(x->x instanceof Map).map(Json::obj).toList();
        if(raw instanceof Map<?,?>)return List.of(obj(raw));
        return List.of();
    }
    private List<D> live(D source) {
        String adapter=source.s("adapter"),base=ENDPOINTS.get(adapter);
        if(!settings.liveSources()||base==null)throw problem("SOURCE_NOT_APPROVED","Live source is not approved.");
        String url=base+(adapter.equals("openalex")?
            "?search=knowledge%20graphs&filter=type:article&per_page=3&page=1&select=id,doi,display_name,publication_year,authorships,primary_location,biblio,cited_by_count":
            "?q=knowledge%20graphs&format=json&h=3&c=0&f=0");
        long started=System.currentTimeMillis();
        try{
            var res=http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10)).header("Accept","application/json")
                .header("User-Agent","ScholarArchivePlanC/1.0").build(),HttpResponse.BodyHandlers.ofInputStream());
            try(var in=res.body()){
                String type=res.headers().firstValue("Content-Type").orElse("").split(";",2)[0].trim().toLowerCase(Locale.ROOT);
                if(!type.matches("[a-z0-9.+-]{1,48}/[a-z0-9.+-]{1,48}"))type="";
                D observation=d("httpStatus",res.statusCode(),"contentType",type.isEmpty()?null:type,"elapsedMs",Math.max(0,System.currentTimeMillis()-started));
                if(res.statusCode()==429||res.statusCode()>=500)throw new SourceProblem(res.statusCode()==429?"SOURCE_RATE_LIMIT":"SOURCE_UNAVAILABLE",
                    "Source is temporarily unavailable.",observation,retrySeconds(res.headers().firstValue("Retry-After").orElse("")));
                if(res.statusCode()!=200)throw new SourceProblem("SOURCE_HTTP","Upstream returned HTTP "+res.statusCode()+".",observation,0);
                if(Set.of("text/html","application/xhtml+xml").contains(type))
                    throw new SourceProblem("SOURCE_FORMAT",(adapter.equals("dblp")?"DBLP":"OpenAlex")+" returned HTML instead of JSON. No further request was sent.",observation,0);
                byte[] b=in.readNBytes(262145);if(b.length>262144)throw new SourceProblem("SOURCE_FORMAT","The metadata response exceeded its size limit.",observation,0);
                D root;
                try{root=Json.read(b);}catch(ApiError ex){throw new SourceProblem("SOURCE_FORMAT","The source did not return valid JSON metadata.",observation,0);}
                if(adapter.equals("openalex")){
                    if(!(root.get("results") instanceof List))throw new SourceProblem("SOURCE_FORMAT","OpenAlex returned an unexpected schema.",observation,0);
                    return root.rows("results").stream().limit(LIMIT).map(r->{
                        String key=r.s("id").replaceFirst("^https://openalex\\.org/","");
                        var authors=r.rows("authorships").stream().map(a->a.o("author").s("display_name")).filter(a->!a.isBlank()).limit(80).toList();
                        return d("sourceIdentifier",key,"type","PAPER","title",r.s("display_name"),"year",r.n("publication_year"),
                            "authors",authors,"fields",List.of("F0812"),"paper",d("doi",r.get("doi"),"publicationYear",r.n("publication_year"),
                                "citationCount",r.n("cited_by_count"),"journalOrConference",r.o("primary_location").o("source").get("display_name")),
                            "source",d("name","OpenAlex","recordUrl",key.matches("W[0-9]+")?"https://openalex.org/"+key:null));
                    }).toList();
                }
                D results=root.o("result").o("hits");
                if(results.isEmpty())throw new SourceProblem("SOURCE_FORMAT","DBLP returned an unexpected schema.",observation,0);
                return asRows(results.get("hit")).stream().limit(LIMIT).map(hit->{
                    D info=hit.o("info");
                    var raw=info.o("authors").get("author");List<?> list=raw instanceof List<?> a?a:raw==null?List.of():List.of(raw);
                    var authors=list.stream().map(a->a instanceof String s?s:obj(a).s("text")).filter(a->!a.isBlank()).limit(80).toList();
                    long year=0;try{year=Long.parseLong(info.s("year"));}catch(NumberFormatException ignored){}
                    return d("sourceIdentifier",info.s("key"),"type","PAPER","title",info.s("title"),"year",year,"authors",authors,
                        "fields",List.of("F0812"),"paper",d("doi",info.get("doi"),"publicationYear",year,"journalOrConference",info.get("venue")),
                        "source",d("name","DBLP","recordUrl",Json.https(info.s("url"))));
                }).toList();
            }
        }catch(InterruptedException e){Thread.currentThread().interrupt();throw problem("SOURCE_UNREACHABLE","Source request was interrupted.");}
        catch(IOException e){throw new SourceProblem("SOURCE_UNREACHABLE","Could not connect to the approved source.",null,5);}
    }
    private static long retrySeconds(String header){
        try{long s=Long.parseLong(header);if(s>0)return s;}catch(NumberFormatException ignored){}
        try{return Math.max(1,java.time.ZonedDateTime.parse(header,java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toEpochSecond()-Auth.epoch());}
        catch(Exception e){return 5;}
    }
    private List<D> fetch(D task,D src){
        List<D> rows;
        if(src.s("adapter").equals("template")){
            D material=store.find("imports",task.s("importMaterialId"));if(material==null)throw problem("IMPORT_NOT_FOUND","The authorized import is missing.");
            try{
                Object raw=Json.parse(objects.get(material.s("objectKey")));
                rows=asRows(raw instanceof List<?>?raw:obj(raw).get("records"));
            }catch(ApiError e){throw problem("IMPORT_FORMAT","The authorized template cannot be read.");}
        }else rows=live(src);
        D scope=task.o("scope");D watermark=store.find("watermarks",task.s("scopeKey"));
        Set<String> prior=watermark==null||task.s("mode").equals("FULL")?Set.of():new HashSet<>(watermark.ids("fingerprints"));
        var out=new ArrayList<D>();
        for(D row:rows){
            if(!scope.ids("types").contains(row.s("type")))continue;
            long y=Records.year(row);
            if(y==0){String date=row.o("award").s("awardDate",row.o("patent").s("applicationDate",row.o("project").s("startDate")));
                if(date.matches("\\d{4}.*"))y=Long.parseLong(date.substring(0,4));}
            if(scope.n("yearFrom")>0&&y<scope.n("yearFrom")||scope.n("yearTo")>0&&(y==0||y>scope.n("yearTo")))continue;
            List<?> selected=Json.list(row.get("fields"));
            if(!scope.ids("fieldIds").isEmpty()&&selected.stream().noneMatch(v->scope.ids("fieldIds").contains(v instanceof String s?s:obj(v).s("fieldId"))))continue;
            String fingerprint=signature(row);if(prior.contains(fingerprint))continue;
            D payload=row.select("sourceIdentifier","type","title","year","authors","institutions","fields","abstractText","source","paper","patent","project","award");
            if(payload.o("source").isEmpty())payload.put("source",d("name","Authorized template","recordUrl",null));
            out.add(payload.with("_fingerprint",fingerprint));
            if(out.size()>=LIMIT)break;
        }
        return out;
    }

    public boolean crawl(){
        D lease=store.tx(()->{
            long now=Auth.epoch();
            for(D t:store.all("tasks").stream().filter(this::forJob).sorted(Comparator.comparing(t->t.s("createdAt"))).toList()){
                if(!Harvest.active(t)||!Set.of("WAITING","FETCHING").contains(t.s("phase"))||t.n("leaseUntil")>now)continue;
                if(t.s("status").equals("STOPPING")){harvest.finish(t,"STOPPED");return d();}
                if(t.n("next")>now)continue;
                D found=harvest.step(t,"status","RUNNING","phase","FETCHING","progress",null,"phaseProgress",null,
                    "startedAt",t.get("startedAt")==null?time():t.s("startedAt"),"startedEpoch",t.n("startedEpoch")==0?now:t.n("startedEpoch"),
                    "leaseId",id("WL"),"leaseUntil",now+45);
                harvest.save(found);return found;
            }
            return null;
        });
        if(lease==null)return false;if(lease.isEmpty())return true;
        try{
            D source=harvest.source(lease.s("sourceId"));List<D> payload=fetch(lease,source);
            String key="raw/"+lease.s("taskId")+"/"+lease.s("leaseId");objects.put(key,Json.bytes(payload),"application/json");
            store.tx(()->{
                D latest=store.require("tasks",lease.s("taskId"));if(!latest.s("leaseId").equals(lease.s("leaseId")))return null;
                D saved=harvest.step(latest,"rawObject",key,"fetchedCount",payload.size(),"estimatedTotal",payload.size(),
                    "phase","GOVERNING","progress",40,"phaseProgress",0,"leaseId","","leaseUntil",0,"checkpoint",d("batchNo",0,"cursorSaved",true,"savedAt",time()));
                if(latest.s("status").equals("STOPPING"))harvest.finish(saved,"STOPPED");else harvest.save(saved);return null;
            });
        }catch(RuntimeException e){
            SourceProblem problem=e instanceof SourceProblem s?s:problem("TASK_ERROR","Unable to fetch source metadata.");
            store.tx(()->{
                D latest=store.require("tasks",lease.s("taskId"));if(!latest.s("leaseId").equals(lease.s("leaseId")))return null;
                if(latest.s("status").equals("STOPPING")){harvest.finish(latest,"STOPPED");return null;}
                Object[] err={"errorCode",problem.code,"errorMessage",problem.getMessage(),"observation",problem.observation,
                    "retryAfter",problem.seconds==0?0:Auth.epoch()+problem.seconds,"leaseId","","leaseUntil",0};
                if(problem.seconds>0&&latest.n("autoRetries")<2){
                    D next=harvest.step(latest,err).with("autoRetries",latest.n("autoRetries")+1,"next",Auth.epoch()+problem.seconds);
                    harvest.save(next);
                }else harvest.finish(latest.with(err),"FAILED","failedCount",1);
                return null;
            });
        }
        return true;
    }
    private boolean govern(){
        D scan=store.all("tasks").stream().filter(this::forJob).filter(t->Harvest.active(t)&&Set.of("GOVERNING","INDEXING").contains(t.s("phase")))
            .sorted(Comparator.comparing(t->t.s("createdAt"))).findFirst().orElse(null);
        if(scan==null)return false;
        if(scan.s("status").equals("STOPPING")){
            return store.tx(()->{D t=store.require("tasks",scan.s("taskId"));if(t.s("status").equals("STOPPING"))harvest.finish(t,"STOPPED");return true;});
        }
        List<D> payload=asRows(Json.parse(objects.get(scan.s("rawObject"))));
        return store.tx(()->{
            D task=store.require("tasks",scan.s("taskId"));
            if(task.n("version")!=scan.n("version"))return true;
            long cursor=task.n("processedCount");
            if(cursor<payload.size()){
                D raw=payload.get((int)cursor);String key=task.s("taskId")+":"+cursor,recordId=id("R");
                var versions=new ArrayList<>(task.rows("recordVersions"));var errors=new ArrayList<>(task.rows("errors"));
                long bad=task.n("quarantinedCount"),merged=task.n("mergedCount");
                try{
                    var published=records.publish(raw,null,null,task.s("sourceId"),raw.s("sourceIdentifier"));
                    if(published.changed())versions.add(published.record().select("achievementId","version"));else merged++;
                }catch(ApiError error){
                    if(error.status()>=500)throw error;
                    D g=d("id",key,"taskId",task.s("taskId"),"recordId",recordId,"status","QUARANTINED","reason",error.getMessage(),"candidate",raw,
                        "updatedAt",time(),"version",1,"reviewComment",null,"achievementId",null);
                    store.save("governance",key,g);bad++;
                    errors.add(d("recordId",recordId,"stage","GOVERNING","errorCode","QUALITY_QUARANTINED","message",error.getMessage()));
                }
                long done=cursor+1;long progress=Math.min(80,40+40*done/Math.max(payload.size(),1));
                harvest.save(harvest.step(task,"status","RUNNING","processedCount",done,"quarantinedCount",bad,"mergedCount",merged,"progress",progress,
                    "phaseProgress",100*done/Math.max(payload.size(),1),"checkpoint",d("batchNo",done,"cursorSaved",true,"savedAt",time()),
                    "acceptedCount",versions.size(),"recordVersions",versions,"errors",errors));
            }else{
                List<D> versions=task.rows("recordVersions");
                long indexed=versions.stream().filter(r->{D done=store.find("indexAcks",r.s("achievementId"));return done!=null&&done.n("version")>=r.n("version");}).count();
                if(indexed<versions.size()){
                    boolean dead=versions.stream().anyMatch(v->store.find("indexDead",v.s("achievementId")+":"+v.n("version"))!=null);
                    if(dead)harvest.finish(task,"FAILED","errorCode","INDEX_TIMEOUT","errorMessage","Search indexing could not be confirmed.",
                        "failedCount",1,"indexedCount",indexed);
                    else if(!task.s("phase").equals("INDEXING")||task.n("indexedCount")!=indexed)
                        harvest.save(harvest.step(task,"status","RUNNING","phase","INDEXING","indexedCount",indexed,"progress",80+19*indexed/versions.size(),"phaseProgress",100*indexed/versions.size()));
                }else{
                    D before=store.find("watermarks",task.s("scopeKey"));
                    Set<String> fingerprints=new LinkedHashSet<>(before==null?List.of():before.ids("fingerprints"));
                    payload.forEach(r->fingerprints.add(r.s("_fingerprint")));
                    store.save("watermarks",task.s("scopeKey"),d("fingerprints",fingerprints.stream().skip(Math.max(0,fingerprints.size()-1000)).toList(),"updatedAt",time()));
                    harvest.finish(task,"SUCCEEDED","indexedCount",indexed);
                }
            }
            return true;
        });
    }
    private boolean indexOne(){
        D event=store.all("indexEvents").stream().filter(x->x.n("next")<=Auth.epoch()).findFirst().orElse(null);
        if(event==null)return false;
        String id=event.s("eventId"),achievement=event.s("achievementId");
        D record=store.find("achievements",achievement);
        if(!Records.visible(record)){store.delete("indexEvents",id);return true;}
        try{
            index.upsert(record);
            store.tx(()->{D old=store.find("indexAcks",achievement);
                if(old==null||record.n("version")>old.n("version"))store.save("indexAcks",achievement,d("version",record.n("version"),"updatedAt",time()));
                store.delete("indexEvents",id);return null;
            });
        }catch(ApiError error){
            store.tx(()->{D latest=store.find("indexEvents",id);if(latest==null)return null;
                long tries=latest.n("attempts")+1;
                if(tries>=4){store.save("indexDead",id,latest.with("attempts",tries));store.delete("indexEvents",id);}
                else store.save("indexEvents",id,latest.with("attempts",tries,"next",Auth.epoch()+tries*2));
                return null;
            });
        }
        return true;
    }
    private boolean repairOne(){
        return store.tx(()->{
            var items=store.all("governanceEvents");if(items.isEmpty())return false;D job=items.get(0);String id=job.s("id");
            D record=store.find("governance",id);
            if(record!=null&&record.b("resolutionPending")){
                D data=record.o("candidate").with();data.putAll(job.o("correction"));
                try{
                    D r=records.publish(data,null,job.s("actor"),null,"").record();
                    store.save("governance",id,record.with("resolutionPending",false,"status","RESOLVED","achievementId",r.s("achievementId"),"version",record.n("version")+1,"updatedAt",time()));
                }catch(ApiError e){
                    if(e.status()>=500)throw e;
                    store.save("governance",id,record.with("resolutionPending",false,"reason",e.getMessage(),"version",record.n("version")+1));
                }
            }
            store.delete("governanceEvents",id);return true;
        });
    }
    public boolean data(){
        if(settings.jobId().equals("outbox"))return indexOne()|changes.processOne()|repairOne();
        return indexOne()|govern()|(settings.jobId().isBlank()&&(changes.processOne()|repairOne()));
    }
    public boolean done(){
        if(settings.jobId().isBlank()||settings.jobId().equals("outbox"))return false;
        D t=store.find("tasks",settings.jobId());
        return t==null||Harvest.TERMINAL.contains(t.s("status"))||
            settings.role()==Settings.Role.CRAWL_EXECUTOR&&!Set.of("WAITING","FETCHING").contains(t.s("phase"));
    }
}
