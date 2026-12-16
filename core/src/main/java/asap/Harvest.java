package asap;

import java.util.*;
import java.nio.charset.StandardCharsets;
import static asap.Json.*;
import static asap.Wire.Result.*;

public final class Harvest {
    static final Set<String> TERMINAL=Set.of("FAILED","STOPPED","SUCCEEDED");
    static final String[] DETAIL={"taskId","sourceId","sourceName","mode","status","phase","progress","phaseProgress","fetchedCount","processedCount","acceptedCount",
        "indexedCount","quarantinedCount","failedCount","estimatedTotal","executionAttempt","errorCode","errorMessage","checkpoint","version","startedAt","createdAt","finishedAt","pollAfterSeconds"};
    final Store store;
    final ObjectsStore objects;
    final Auth auth;
    final Settings settings;
    Harvest(Store store,ObjectsStore objects,Auth auth,Settings settings){this.store=store;this.objects=objects;this.auth=auth;this.settings=settings;}
    static boolean active(D t){return t.b("requested")&&!TERMINAL.contains(t.s("status"));}
    D source(String id){
        D s=store.find("sources",id);
        if(s==null||!s.b("enabled")||!s.s("whitelistStatus").equals("APPROVED")||s.s("licenseSummary").isBlank())throw ApiError.of(40302,"The data source is not approved or enabled.");
        return s;
    }
    static List<String> actions(D t){
        return switch(t.s("status")){
            case "PENDING"->t.b("requested")?List.of():List.of("start");
            case "RUNNING"->List.of("stop");
            case "STOPPED"->List.of("start");
            case "FAILED"->t.n("retryAfter")>Auth.epoch()?List.of():List.of("retry");
            default->List.of();
        };
    }
    private D task(String id){return store.require("tasks",id);}
    void save(D t){store.save("tasks",t.s("taskId"),t);}
    D step(D t,Object... patch){
        return t.with(patch).with("version",t.n("version")+1);
    }
    static String statusUrl(D t){return "/api/v1/tasks/"+t.s("taskId");}
    void finish(D t,String status,Object... patch){
        D next=step(t,patch).with("status",status,"requested",false,"leaseId","","leaseUntil",0,"finishedAt",time(),"finishedEpoch",Auth.epoch());
        if(status.equals("SUCCEEDED"))next=next.with("phase","FINISHED","progress",100,"phaseProgress",100);
        var attempts=new ArrayList<>(t.rows("attemptReports"));
        attempts.add(next.select("executionAttempt","status","startedAt","finishedAt","errorCode"));
        save(next.with("attemptReports",attempts));
    }
    private void exclusive(String s,String task){
        if(store.all("tasks").stream().anyMatch(t->t.s("sourceId").equals(s)&&!t.s("taskId").equals(task)&&active(t)))
            throw ApiError.conflict("A job is already active for this source.");
    }
    private static D accept(D t){return t.select("taskId","status","phase","progress","version","pollAfterSeconds").with("statusUrl",statusUrl(t));}
    private static Wire.Result accepted(D t){return new Wire.Result(202,accept(t),Map.of("Location",statusUrl(t),"Retry-After","5"),null);}
    private static D detail(D t){return t.select(DETAIL).with("allowedActions",actions(t));}
    private D scope(D raw,D source){
        var types=raw.ids("types");if(types.isEmpty()||!source.ids("supportedTypes").containsAll(types))
            throw ApiError.of(40002,"Select supported record types.");
        var fields=raw.ids("fieldIds");
        if(fields.stream().anyMatch(id->store.find("fields",id)==null))throw ApiError.of(40002,"Select existing research fields.");
        if(raw.n("yearFrom")>0&&raw.n("yearTo")>0&&raw.n("yearTo")<raw.n("yearFrom"))throw ApiError.of(40002,"End year precedes the start year.");
        return d("types",types.stream().sorted().toList(),"fieldIds",fields.stream().sorted().toList(),
            "yearFrom",raw.get("yearFrom"),"yearTo",raw.get("yearTo"));
    }
    private D newTask(Wire.Call c){
        D b=c.body,s=source(b.s("sourceId"));D scope=scope(b.o("scope"),s);
        boolean execute=!Boolean.FALSE.equals(b.get("autoStart"));
        if(execute)exclusive(s.s("sourceId"),"");
        if(s.s("adapter").equals("template")){
            D upload=store.find("imports",b.s("importMaterialId"));
            if(upload==null||!upload.s("sourceId").equals(s.s("sourceId")))throw ApiError.of(40002,"Upload an authorized JSON template first.");
        }else if(!b.s("importMaterialId").isBlank())throw ApiError.of(40002,"This source does not use import files.");
        if(!s.s("adapter").equals("template")&&!settings.liveSources())throw ApiError.of(40302,"Live harvesting is disabled in this deployment.");
        D t=d("taskId",id("T"),"sourceId",s.s("sourceId"),"sourceName",s.s("name"),"mode",b.s("mode","INCREMENTAL"),"scope",scope,
            "scopeKey",signature(d("source",s.s("sourceId"),"scope",scope)),"importMaterialId",b.get("importMaterialId"),"remark",b.get("remark"),
            "status","PENDING","phase","WAITING","progress",0,"phaseProgress",0,"version",1,"fetchedCount",0,"processedCount",0,
            "acceptedCount",0,"indexedCount",0,"quarantinedCount",0,"failedCount",0,"mergedCount",0,"estimatedTotal",null,
            "executionAttempt",1,"errorCode",null,"errorMessage",null,"checkpoint",null,"requested",execute,"createdAt",time(),"startedAt",null,
            "finishedAt",null,"pollAfterSeconds",2,"attemptReports",List.of(),"errors",List.of(),"recordVersions",List.of());
        save(t);auth.audit(c,"CRAWL_TASK_CREATE","CRAWL_TASK",t.s("taskId"),"SUCCESS");return t;
    }
    private Wire.Result control(Wire.Call c,String cmd){
        return store.tx(()->{
            D t=task(c.p.s("taskId"));
            ApiError.version(t,c.body.n("expectedVersion"));
            if(!actions(t).contains(cmd))throw ApiError.conflict("This command is not available. The data source may be in cooldown.");
            D next;
            if(cmd.equals("stop"))next=step(t,"status","STOPPING");
            else{
                exclusive(t.s("sourceId"),t.s("taskId"));source(t.s("sourceId"));
                boolean wasQueued=t.get("startedAt")!=null;
                String phase=t.s("rawObject").isEmpty()?"WAITING":t.s("phase").equals("INDEXING")?"INDEXING":"GOVERNING";
                next=step(t,"status","PENDING","phase",phase,"requested",true,"executionAttempt",t.n("executionAttempt")+(wasQueued?1:0),
                    "startedAt",null,"finishedAt",null,"errorCode",null,"errorMessage",null,"failedCount",0,"retryAfter",0,
                    "leaseId","","leaseUntil",0,"observation",null,"next",0,"autoRetries",0);
            }
            save(next);auth.audit(c,"HARVEST_"+cmd.toUpperCase(Locale.ROOT),"CRAWL_TASK",t.s("taskId"),"SUCCESS");return accepted(next);
        });
    }
    private D report(D t,D q){
        var stages=List.of(d("stage","FETCHING","count",t.n("fetchedCount")),d("stage","GOVERNING","count",t.n("processedCount")),d("stage","INDEXING","count",t.n("indexedCount")));
        List<D> errors=new ArrayList<>(t.rows("errors"));
        if(!t.s("errorCode").isBlank())errors.add(d("recordId",t.s("taskId"),"stage",t.s("phase"),"errorCode",t.s("errorCode"),"message",t.s("errorMessage")));
        D page=Records.page(errors,d("page",q.n("errorPage")>0?q.n("errorPage"):1,"pageSize",q.n("errorPageSize")>0?q.n("errorPageSize"):20));
        return d("taskId",t.s("taskId"),"status",t.s("status"),"partial",!TERMINAL.contains(t.s("status")),"stageCounts",stages,"errors",page.get("list"),
            "errorPage",page.get("page"),"errorPageSize",page.get("pageSize"),"errorTotal",page.get("total"),"lastCheckpoint",t.get("checkpoint"),
            "durationSeconds",t.n("startedEpoch")==0?null:Math.max(0,(t.n("finishedEpoch")==0?Auth.epoch():t.n("finishedEpoch"))-t.n("startedEpoch")),
            "qualitySummary",d("duplicateMergedCount",t.n("mergedCount"),"quarantinedCount",t.n("quarantinedCount"),"unclassifiedCount",0,
                "duplicateRate",t.n("processedCount")==0?0:t.n("mergedCount")/(double)t.n("processedCount")),"attemptReports",t.rows("attemptReports"));
    }
    private D diagnostics(D t){
        String error=t.s("errorCode"),src=t.s("sourceId");
        String category=switch(error){
            case "SOURCE_FORMAT"->t.s("errorMessage").contains("HTML")?"RESPONSE_HTML":"RESPONSE_FORMAT";
            case "SOURCE_UNREACHABLE"->"CONNECTIVITY";case "SOURCE_RATE_LIMIT"->"RATE_LIMIT";
            case "SOURCE_UNAVAILABLE"->"SOURCE_UNAVAILABLE";case "SOURCE_HTTP"->"HTTP_RESPONSE";
            case "IMPORT_NOT_FOUND","IMPORT_FORMAT"->"IMPORT";case "INDEX_TIMEOUT","TASK_INCOMPLETE"->"INDEX";
            case ""->"NONE";default->"SOURCE_POLICY";
        };
        D source=store.find("sources",src);
        String endpoint=source==null?null:HarvestWorker.ENDPOINTS.get(source.s("adapter"));
        return t.select("taskId","sourceId","status","phase","executionAttempt","errorCode","scope","checkpoint").with("category",category,"endpoint",endpoint,
            "expectedContentType",endpoint==null?null:"application/json","response",t.get("observation"),"checkedAt",time(),
            "retryAfterSeconds",t.n("retryAfter")>Auth.epoch()?t.n("retryAfter")-Auth.epoch():null,"canRetry",actions(t).contains("retry"),"blockingTaskId",null,
            "allowedAlternativeSourceIds",settings.liveSources()?List.of("DS-OPENALEX","DS-TEMPLATE").stream().filter(k->!k.equals(src)).toList():
                src.equals("DS-TEMPLATE")?List.of():List.of("DS-TEMPLATE"),
            "counts",t.select("fetchedCount","processedCount","acceptedCount","indexedCount","quarantinedCount","failedCount"),
            "checks",List.of(d("key","SOURCE_POLICY","status",source!=null&&source.b("enabled")?"PASS":"FAIL"),
                d("key","SOURCE_RESPONSE","status",error.isBlank()?"NOT_OBSERVED":"FAIL"),
                d("key","CHECKPOINT","status",t.get("checkpoint")==null?"NOT_OBSERVED":"PASS"),
                d("key","INDEX","status",t.n("acceptedCount")==t.n("indexedCount")?"PASS":"WARN")));
    }
    Wire.Result run(Wire.Call c){
        D q=c.q;
        return switch(c.op){
            case "listDataSources"->ok(Records.page(store.all("sources").stream().filter(s->!q.containsKey("enabled")||s.b("enabled")==q.b("enabled"))
                    .map(s->s.with("activeTaskId",store.all("tasks").stream().filter(t->active(t)&&t.s("sourceId").equals(s.s("sourceId"))).map(t->t.s("taskId")).findFirst().orElse(null))).toList(),q));
            case "uploadImportMaterial"->{
                String sid=c.textPart("sourceId");D s=source(sid);
                if(!s.s("adapter").equals("template"))throw ApiError.of(41501,"Choose a template import source.");
                var f=c.part("file");if(f.body().length>8*1024*1024)throw ApiError.of(41301,"Import file is too large.");
                Object parsed=Json.parse(f.body());
                List<?> rows=parsed instanceof List<?> a?a:Json.list(obj(parsed).get("records"));
                if(rows.isEmpty()||rows.stream().anyMatch(x->!(x instanceof Map)))throw ApiError.of(40002,"The template must contain an array of records.");
                String id=id("IM"),key="imports/"+id;
                objects.put(key,f.body(),"application/json");
                D value=d("importMaterialId",id,"sourceId",sid,"fileName",clean(f.fileName(),160),"objectKey",key,"size",f.body().length,"status","AVAILABLE","createdAt",time());
                store.save("imports",id,value);yield at(201,value.select("importMaterialId","sourceId","fileName","size","status"),"/api/v1/admin/import-materials/"+id);
            }
            case "createCrawlTask"->store.tx(()->{D t=newTask(c);return t.b("requested")?accepted(t):at(201,accept(t),"/api/v1/admin/crawl-tasks/"+t.s("taskId"));});
            case "getCrawlTask","getTask"->ok(detail(task(c.p.s("taskId"))));
            case "getCrawlTaskReport"->ok(report(task(c.p.s("taskId")),q));
            case "getCrawlTaskDiagnostics"->ok(diagnostics(task(c.p.s("taskId"))));
            case "listCrawlTasks"->{
                var all=store.all("tasks");
                var rows=all.stream().filter(a->List.of("sourceId","status","mode").stream().allMatch(k->q.s(k).isBlank()||q.s(k).equals(a.s(k))))
                    .sorted(Comparator.comparing((D a)->a.s("createdAt")).reversed().thenComparing(a->a.s("taskId"))).map(Harvest::detail).toList();
                String today=time().substring(0,10);
                var done=all.stream().filter(t->t.s("status").equals("SUCCEEDED")&&t.s("finishedAt").startsWith(today)).toList();
                yield ok(Records.page(rows,q).with("summary",d("runningCount",all.stream().filter(Harvest::active).count(),"completedTodayCount",done.size(),
                    "attentionCount",all.stream().filter(t->Set.of("STOPPED","FAILED").contains(t.s("status"))).count(),
                    "indexedTodayCount",done.stream().mapToLong(t->t.n("indexedCount")).sum(),"summaryAsOf",time())));
            }
            case "startCrawlTask"->control(c,"start");
            case "stopCrawlTask"->control(c,"stop");
            case "retryCrawlTask"->control(c,"retry");
            case "listGovernanceRecords"->ok(Records.page(store.all("governance").stream().filter(a->List.of("status","taskId").stream()
                .allMatch(k->q.s(k).isBlank()||q.s(k).equals(a.s(k)))).sorted(Comparator.comparing((D a)->a.s("updatedAt")).reversed()).toList(),q));
            case "resolveGovernanceRecord"->store.tx(()->{
                String id=c.p.s("id");D old=store.require("governance",id);
                ApiError.version(old,c.body.n("expectedVersion"));
                if(!old.s("status").equals("QUARANTINED")||old.b("resolutionPending"))throw ApiError.conflict("This record has already been handled.");
                if(c.body.s("comment").isBlank())throw ApiError.of(40002,"Explain the decision.");
                D next=old.with("reviewComment",c.body.s("comment"),"updatedAt",time(),"version",old.n("version")+1);
                if(c.body.s("decision").equals("EXCLUDE"))next=next.with("status","EXCLUDED");
                else{
                    if(c.body.o("correction").isEmpty())throw ApiError.of(40002,"Supply at least one correction.");
                    store.save("governanceEvents",id,d("id",id,"actor",c.account(),"correction",c.body.o("correction")));
                    next=next.with("resolutionPending",true);
                }
                store.save("governance",id,next);auth.audit(c,"GOVERNANCE_RESOLVE","CRAWL_TASK",old.s("taskId"),c.body.s("decision"));return ok(next);
            });
            default->throw ApiError.missing();
        };
    }
}
