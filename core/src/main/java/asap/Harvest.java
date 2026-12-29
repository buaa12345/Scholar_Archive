package asap;

import java.util.*;
import java.nio.charset.StandardCharsets;
import static asap.Json.*;
import static asap.Wire.Result.*;

public final class Harvest {
    static final Set<String> TERMINAL=Set.of("FAILED","STOPPED","SUCCEEDED");
    static final String[] DETAIL={"taskId","sourceId","sourceName","mode","status","phase","progress","phaseProgress","fetchedCount","processedCount","acceptedCount",
        "indexedCount","quarantinedCount","failedCount","estimatedTotal","executionAttempt","errorCode","errorMessage","checkpoint","version","startedAt","createdAt","finishedAt","pollAfterSeconds",
        "scope","insertedCount","updatedCount","linkedCount","unchangedCount","staleCount","filteredCount","reviewCount","fetchBatches","governBatch","truncated","hasBacklog"};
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
            if(upload==null||!upload.s("sourceId").equals(s.s("sourceId")))throw ApiError.of(40002,"Upload an authorized metadata file first.");
        }else if(!b.s("importMaterialId").isBlank())throw ApiError.of(40002,"This source does not use import files.");
        if(!s.s("adapter").equals("template")&&!settings.liveSources())throw ApiError.of(40302,"Live harvesting is disabled in this deployment.");
        if(!s.s("adapter").equals("template")&&execute)throw ApiError.field("autoStart","Save a draft and explicitly start live harvesting.");
        String query=s.s("adapter").equals("template")?"":Settings.get("ASAP_LIVE_QUERY","knowledge graphs").strip();
        D scopeIdentity=d("source",s.s("sourceId"),"scope",scope);
        if(!query.isBlank())scopeIdentity.put("query",query);
        D t=d("taskId",id("T"),"sourceId",s.s("sourceId"),"sourceName",s.s("name"),"mode",b.s("mode","INCREMENTAL"),"scope",scope,
            "scopeKey",signature(scopeIdentity),"liveQuery",query,"importMaterialId",b.get("importMaterialId"),"remark",b.get("remark"),
            "status","PENDING","phase","WAITING","progress",0,"phaseProgress",0,"version",1,"fetchedCount",0,"processedCount",0,
            "acceptedCount",0,"indexedCount",0,"quarantinedCount",0,"failedCount",0,"mergedCount",0,"estimatedTotal",null,
            "executionAttempt",1,"errorCode",null,"errorMessage",null,"checkpoint",null,"requested",execute,"createdAt",time(),"startedAt",null,
            "finishedAt",null,"pollAfterSeconds",2,"attemptReports",List.of(),"errors",List.of(),
            "fetchBatches",0,"governBatch",0,"indexBatch",0,"insertedCount",0,"updatedCount",0,"linkedCount",0,
            "unchangedCount",0,"staleCount",0,"filteredCount",0,"reviewCount",0,"unclassifiedCount",0,"sourceWatermark",0);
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
                String phase=switch(t.s("phase")){
                    case "INDEXING"->"INDEXING";
                    case "GOVERNING"->"GOVERNING";
                    default->"WAITING";
                };
                if(cmd.equals("retry")&&phase.equals("INDEXING")){
                    D batch=store.find("harvestBatches",batchId(t.s("taskId"),t.n("indexBatch")));
                    for(D version:batch==null?t.rows("recordVersions"):batch.rows("recordVersions")){
                        String id=version.s("achievementId")+":"+version.n("version");
                        D dead=store.find("indexDead",id);
                        if(dead!=null){store.save("indexEvents",id,dead.with("attempts",0,"next",0));store.delete("indexDead",id);}
                    }
                }
                next=step(t,"status","PENDING","phase",phase,"requested",true,"executionAttempt",t.n("executionAttempt")+(wasQueued?1:0),
                    "startedAt",null,"finishedAt",null,"errorCode",null,"errorMessage",null,"failedCount",0,"retryAfter",0,
                    "leaseId","","leaseUntil",0,"observation",null,"next",0,"autoRetries",0);
            }
            save(next);auth.audit(c,"HARVEST_"+cmd.toUpperCase(Locale.ROOT),"CRAWL_TASK",t.s("taskId"),"SUCCESS");return accepted(next);
        });
    }
    /**
     * Configurable periodic incremental harvest trigger to enforce the <= 7-day source update SLA.
     */
    public List<D> triggerScheduledIncremental(){
        if(!Settings.on("ASAP_SCHEDULED_HARVEST_ENABLED",false)||!settings.liveSources())return List.of();
        long interval;
        try{interval=Math.max(300,Long.parseLong(Settings.get("ASAP_SCHEDULED_HARVEST_INTERVAL_SECONDS","86400")));}
        catch(NumberFormatException e){interval=86400;}
        var sourceIds=Arrays.stream(Settings.get("ASAP_SCHEDULED_HARVEST_SOURCES","DS-OPENALEX,DS-DBLP").split(","))
            .map(String::strip).filter(s->!s.isBlank()).toList();
        return triggerScheduledIncremental(Auth.epoch(),interval,sourceIds);
    }
    List<D> triggerScheduledIncremental(long nowEpoch,long intervalSeconds,List<String> sourceIds){
        var created=new ArrayList<D>();
        for(String sid:sourceIds){
            D task=store.tx(()->{
                D src=store.find("sources",sid);
                if(src==null||!src.b("enabled")||!src.s("whitelistStatus").equals("APPROVED")||src.s("licenseSummary").isBlank())return null;
                if(src.s("adapter").equals("template"))return null;
                if(store.all("tasks").stream().anyMatch(t->t.s("sourceId").equals(sid)&&active(t)))return null;
                String metaKey="scheduled-harvest:"+sid;
                D last=store.find("meta",metaKey);
                if(last!=null&&nowEpoch-last.n("lastTriggeredEpoch")<intervalSeconds)return null;
                D scope=d("types",src.ids("supportedTypes").stream().sorted().toList(),"fieldIds",List.of(),"yearFrom",null,"yearTo",null);
                String query=Settings.get("ASAP_LIVE_QUERY","knowledge graphs").strip();
                D scopeIdentity=d("source",sid,"scope",scope);
                if(!query.isBlank())scopeIdentity.put("query",query);
                D t=d("taskId",id("T"),"sourceId",sid,"sourceName",src.s("name"),"mode","INCREMENTAL","scope",scope,
                    "scopeKey",signature(scopeIdentity),"liveQuery",query,"importMaterialId",null,"remark","Scheduled incremental sync",
                    "status","PENDING","phase","WAITING","progress",0,"phaseProgress",0,"version",1,"fetchedCount",0,"processedCount",0,
                    "acceptedCount",0,"indexedCount",0,"quarantinedCount",0,"failedCount",0,"mergedCount",0,"estimatedTotal",null,
                    "executionAttempt",1,"errorCode",null,"errorMessage",null,"checkpoint",null,"requested",true,"createdAt",time(nowEpoch*1000),
                    "startedAt",null,"finishedAt",null,"pollAfterSeconds",2,"attemptReports",List.of(),"errors",List.of(),
                    "fetchBatches",0,"governBatch",0,"indexBatch",0,"insertedCount",0,"updatedCount",0,"linkedCount",0,
                    "unchangedCount",0,"staleCount",0,"filteredCount",0,"reviewCount",0,"unclassifiedCount",0,"sourceWatermark",0);
                save(t);
                store.save("meta",metaKey,d("lastTriggeredEpoch",nowEpoch,"lastTaskId",t.s("taskId"),"at",time(nowEpoch*1000)));
                auth.auditSystem("SCHEDULED_HARVEST_TRIGGER","CRAWL_TASK",t.s("taskId"),"SUCCESS");
                return t;
            });
            if(task!=null)created.add(task);
        }
        return created;
    }
    static String batchId(String taskId,long batch){return taskId+":"+String.format(Locale.ROOT,"%012d",batch);}
    long unclassified(D task){
        if(task.containsKey("unclassifiedCount"))return task.n("unclassifiedCount");
        // Old task snapshots did not store this counter. Use original warnings, even after manual resolution.
        if(task.n("reviewCount")==0)return 0;
        return store.readSnapshot(()->{
            long count=0;
            for(D issue:store.scan("governance"))
                if(issue.s("taskId").equals(task.s("taskId"))&&issue.rows("warnings").stream().anyMatch(w->w.s("code").equals("UNCLASSIFIED")))count++;
            return count;
        });
    }
    D report(D t,D q){
        var stages=List.of(d("stage","FETCHING","count",t.n("fetchedCount")),d("stage","GOVERNING","count",t.n("processedCount")),d("stage","INDEXING","count",t.n("indexedCount")));
        long currentPage=q.n("errorPage")>0?q.n("errorPage"):1,pageSize=q.n("errorPageSize")>0?q.n("errorPageSize"):20;
        long start=(currentPage-1)*pageSize,total=0;
        var errors=new ArrayList<D>();
        if(t.n("fetchBatches")>0){
            for(long i=0;i<t.n("governBatch");i++){
                D batch=store.find("harvestBatches",batchId(t.s("taskId"),i));if(batch==null)break;
                List<D> issues=batch.rows("errors");
                if(total+issues.size()>start&&errors.size()<pageSize){
                    int from=(int)Math.max(0,start-total),to=(int)Math.min(issues.size(),from+pageSize-errors.size());
                    errors.addAll(issues.subList(from,to));
                }
                total+=issues.size();
            }
        }else{
            List<D> legacy=t.rows("errors");total=legacy.size();
            if(start<total)errors.addAll(legacy.subList((int)start,(int)Math.min(total,start+pageSize)));
        }
        if(!t.s("errorCode").isBlank()){
            if(total>=start&&errors.size()<pageSize)errors.add(d("recordId",t.s("taskId"),"stage",t.s("phase"),"errorCode",t.s("errorCode"),"message",t.s("errorMessage")));
            total++;
        }
        return d("taskId",t.s("taskId"),"status",t.s("status"),"partial",!TERMINAL.contains(t.s("status")),"stageCounts",stages,"errors",errors,
            "errorPage",currentPage,"errorPageSize",pageSize,"errorTotal",total,"lastCheckpoint",t.get("checkpoint"),
            "durationSeconds",t.n("startedEpoch")==0?null:Math.max(0,(t.n("finishedEpoch")==0?Auth.epoch():t.n("finishedEpoch"))-t.n("startedEpoch")),
            "qualitySummary",d("duplicateMergedCount",t.n("mergedCount"),"quarantinedCount",t.n("quarantinedCount"),"unclassifiedCount",unclassified(t),
                "duplicateRate",t.n("processedCount")==0?0:t.n("mergedCount")/(double)t.n("processedCount")),"attemptReports",t.rows("attemptReports"),
            "outcomes",t.select("insertedCount","updatedCount","linkedCount","unchangedCount","staleCount","quarantinedCount","filteredCount","reviewCount"));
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
                    .map(s->s.with("available",s.b("enabled")&&s.s("whitelistStatus").equals("APPROVED")&&
                        (s.s("adapter").equals("template")||settings.liveSources()),"activeTaskId",store.all("tasks").stream()
                        .filter(t->active(t)&&t.s("sourceId").equals(s.s("sourceId"))).map(t->t.s("taskId")).findFirst().orElse(null))).toList(),q));
            case "uploadImportMaterial"->{
                String sid=c.textPart("sourceId");D s=source(sid);
                if(!s.s("adapter").equals("template"))throw ApiError.of(41501,"Choose a template import source.");
                var f=c.part("file");
                String id=id("IM"),key="imports/"+id;
                var staged=ImportFiles.stage(f,key,s,objects);
                D value=d("importMaterialId",id,"sourceId",sid,"fileName",clean(f.fileName(),160),"objectKey",key,"size",f.body().length,
                    "checksum",sha(f.body()),"status","AVAILABLE","createdAt",time(),"format",staged.format(),"rowCount",staged.count(),"batchCount",staged.batches());
                store.tx(()->{store.save("imports",id,value);auth.audit(c,"IMPORT_UPLOAD","IMPORT_MATERIAL",id,"SUCCESS");return null;});
                yield at(201,value.select("importMaterialId","sourceId","fileName","size","status","checksum","format","rowCount","batchCount"),"/api/v1/admin/import-materials/"+id);
            }
            case "createCrawlTask"->store.tx(()->{D t=newTask(c);return t.b("requested")?accepted(t):at(201,accept(t),"/api/v1/admin/crawl-tasks/"+t.s("taskId"));});
            case "getCrawlTask","getTask"->ok(detail(task(c.p.s("taskId"))));
            case "getCrawlTaskReport"->ok(report(task(c.p.s("taskId")),q));
            case "getCrawlTaskDiagnostics"->ok(diagnostics(task(c.p.s("taskId"))));
            case "listCrawlTasks"->{
                var all=store.all("tasks");
                long fromMs=Changes.parseRangeBound(q.s("createdFrom"),false),toMs=Changes.parseRangeBound(q.s("createdTo"),true);
                var rows=all.stream()
                    .filter(a->List.of("sourceId","status","mode").stream().allMatch(k->q.s(k).isBlank()||q.s(k).equals(a.s(k))))
                    .filter(a->{
                        if(fromMs<=0&&toMs<=0)return true;
                        long ts=Governance.sourceTime(d("updatedAt",a.s("createdAt")));
                        return ts>0&&(fromMs<=0||ts>=fromMs)&&(toMs<=0||ts<=toMs);
                    })
                    .sorted(Comparator.comparing((D a)->a.s("createdAt")).reversed().thenComparing(Comparator.comparing((D a)->a.s("taskId")).reversed()))
                    .map(Harvest::detail).toList();
                String today=time().substring(0,10);
                var done=all.stream().filter(t->t.s("status").equals("SUCCEEDED")&&t.s("finishedAt").startsWith(today)).toList();
                yield ok(Records.page(rows,q).with("summary",d("runningCount",all.stream().filter(Harvest::active).count(),"completedTodayCount",done.size(),
                    "attentionCount",all.stream().filter(t->Set.of("STOPPED","FAILED").contains(t.s("status"))).count(),
                    "indexedTodayCount",done.stream().mapToLong(t->t.n("indexedCount")).sum(),
                    "backlogCount",store.all("watermarks").stream().filter(w->w.b("hasBacklog")).count(),
                    "summaryAsOf",time())));
            }
            case "startCrawlTask"->control(c,"start");
            case "stopCrawlTask"->control(c,"stop");
            case "retryCrawlTask"->control(c,"retry");
            case "listGovernanceRecords"->ok(Records.page(store.all("governance").stream().filter(a->List.of("status","taskId").stream()
                .allMatch(k->q.s(k).isBlank()||q.s(k).equals(a.s(k)))).sorted(Comparator.comparing((D a)->a.s("updatedAt")).reversed()).toList(),q));
            case "getIndexReconciliation"->ok(IndexReconciliation.status(store));
            case "startIndexReconciliation"->store.tx(()->{
                D job=IndexReconciliation.start(store,c.account());auth.audit(c,"INDEX_RECONCILIATION","INDEX",job.s("id"),"SUCCESS");
                return at(202,job,"/api/v1/admin/index-reconciliation");
            });
            case "listAchievementSources"->{
                String id=c.p.s("achievementId");store.require("achievements",id);
                var current=store.project("sourceIdentity",v->v.s("achievementId").equals(id)&&v.containsKey("sourceId")?v:null);
                var history=store.all("sourceObservations").stream().filter(v->v.s("achievementId").equals(id))
                    .sorted(Comparator.comparing((D v)->v.s("capturedAt")).reversed()).toList();
                yield ok(d("bindings",current,"history",Records.page(history,q)));
            }
            case "resolveGovernanceRecord"->store.tx(()->{
                String id=c.p.s("id");D old=store.require("governance",id);
                ApiError.version(old,c.body.n("expectedVersion"));
                String decision=c.body.s("decision");
                boolean split=decision.equals("SPLIT");
                if(old.b("resolutionPending")||!(split?old.s("status").equals("RESOLVED")&&old.s("resolvedDecision").equals("LINK"):
                    Set.of("QUARANTINED","PENDING_REVIEW").contains(old.s("status"))))throw ApiError.conflict("This decision is unavailable for the current status.");
                if(c.body.s("comment").isBlank())throw ApiError.of(40002,"Explain the decision.");
                D next=old.with("reviewComment",c.body.s("comment"),"updatedAt",time(),"version",old.n("version")+1);
                if(decision.equals("EXCLUDE"))next=next.with("status","EXCLUDED");
                else{
                    if(decision.equals("CORRECT")&&c.body.o("correction").isEmpty())throw ApiError.of(40002,"Supply at least one correction.");
                    String target=c.body.s("targetAchievementId");
                    if(decision.equals("LINK")&&!old.ids("candidateAchievementIds").contains(target))
                        throw ApiError.field("targetAchievementId","Choose a candidate shown on this review.");
                    D event=d("id",id,"actor",c.account(),"correction",c.body.o("correction"),
                        "decision",decision,"targetAchievementId",target);
                    if(decision.equals("CORRECT")&&!old.s("achievementId").isBlank()){
                        D record=store.require("achievements",old.s("achievementId"));
                        event.put("expectedAchievementVersion",record.n("version"));
                    }
                    store.save("governanceEvents",id,event);
                    next=next.with("resolutionPending",true);
                }
                store.save("governance",id,next);
                store.save("governanceHistory",id+":"+next.n("version"),d("recordId",id,"actor",c.account(),"decision",decision,"priorStatus",old.s("status"),
                    "priorAchievementId",old.get("achievementId"),"targetAchievementId",c.body.get("targetAchievementId"),"comment",c.body.s("comment"),"at",time()));
                auth.audit(c,"GOVERNANCE_RESOLVE","CRAWL_TASK",old.s("taskId"),decision);return ok(next);
            });
            default->throw ApiError.missing();
        };
    }
}
