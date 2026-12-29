package asap;

import java.util.*;
import static asap.Json.*;

public final class HarvestWorker {
    static final Map<String,String> ENDPOINTS=LiveSources.ENDPOINTS;
    final Harvest harvest;
    final Store store;
    final Records records;
    final Index index;
    final ObjectsStore objects;
    final Changes changes;
    final Settings settings;
    final Governance governance;
    final LiveSources live;

    HarvestWorker(Harvest harvest,Records records,Index index,Changes changes){
        this.harvest=harvest;this.records=records;this.index=index;this.changes=changes;
        store=harvest.store;objects=harvest.objects;settings=harvest.settings;
        governance=new Governance(store,records);live=new LiveSources(settings);
    }
    private boolean forJob(D task){return settings.jobId().isBlank()||settings.jobId().equals(task.s("taskId"));}
    private List<D> readBatch(String key){
        Object image=Json.parse(objects.get(key));
        return Json.list(image instanceof List<?>?image:obj(image).get("records")).stream().map(Json::obj).toList();
    }
    private LiveSources.Page readSource(D task,D source){
        if(!source.s("adapter").equals("template"))return live.fetch(task,source,store.find("watermarks",task.s("scopeKey")));
        D file=store.find("imports",task.s("importMaterialId"));
        if(file==null)throw LiveSources.fail("IMPORT_NOT_FOUND","The authorized import is missing.");
        long batch=task.n("fetchBatches");
        if(!file.containsKey("batchCount"))return new LiveSources.Page(readBatch(file.s("objectKey")),"",true,false,null);
        if(batch>=file.n("batchCount"))throw LiveSources.fail("IMPORT_FORMAT","The next authorized batch is missing.");
        return new LiveSources.Page(readBatch(ImportFiles.batchKey(file.s("objectKey"),batch)),Long.toString(batch+1),
            batch+1==file.n("batchCount"),false,null);
    }
    private boolean inScope(D row,D scope){
        String type=row.s("type").strip().toUpperCase(Locale.ROOT);
        if(!Records.TYPES.contains(type))return true; // malformed records are reviewed instead of disappearing
        if(!scope.ids("types").contains(type))return false;
        long y=Governance.eventYear(row);
        if(scope.n("yearFrom")>0&&y<scope.n("yearFrom")||scope.n("yearTo")>0&&(y==0||y>scope.n("yearTo")))return false;
        List<String> fields=scope.ids("fieldIds");
        return fields.isEmpty()||Json.list(row.get("fields")).stream()
            .anyMatch(v->fields.contains(v instanceof String s?s:obj(v).s("fieldId")));
    }
    private D nextTask(String... phases){
        return store.all("tasks").stream().filter(this::forJob).filter(Harvest::active)
            .filter(t->Arrays.asList(phases).contains(t.s("phase"))).filter(t->t.n("next")<=Auth.epoch()||t.s("status").equals("STOPPING"))
            .sorted(Comparator.comparing((D t)->t.s("createdAt")).thenComparing(t->t.s("taskId"))).findFirst().orElse(null);
    }
    public boolean crawl(){
        D selected=nextTask("WAITING","FETCHING");
        if(selected==null)return false;
        D lease=store.tx(()->{
            long now=Auth.epoch();
            D task=store.require("tasks",selected.s("taskId"));
            if(task.n("version")!=selected.n("version")||task.n("leaseUntil")>now)return null;
            if(task.s("status").equals("STOPPING")){harvest.finish(task,"STOPPED");return d();}
            D locked=harvest.step(task,"status","RUNNING","phase","FETCHING","progress",null,"phaseProgress",null,
                "startedAt",task.get("startedAt")==null?time():task.s("startedAt"),"startedEpoch",task.n("startedEpoch")==0?now:task.n("startedEpoch"),
                "leaseId",id("WL"),"leaseUntil",now+60);
            harvest.save(locked);return locked;
        });
        if(lease==null)return false;
        if(lease.isEmpty())return true;
        try{
            D source=harvest.source(lease.s("sourceId"));
            var page=readSource(lease,source);
            long batch=lease.n("fetchBatches");
            String key="raw/"+lease.s("taskId")+"/"+batch+"/"+lease.s("leaseId");
            objects.put(key,Json.bytes(page.rows()),"application/json");
            long fetched=lease.n("fetchedCount")+page.rows().size();
            store.tx(()->{
                D task=store.require("tasks",lease.s("taskId"));
                if(!task.s("leaseId").equals(lease.s("leaseId")))return null;
                String id=Harvest.batchId(task.s("taskId"),batch);
                store.save("harvestBatches",id,d("taskId",task.s("taskId"),"batchNo",batch,"rawObject",key,
                    "digest",signature(page.rows()),"rowCount",page.rows().size(),"fetchedAt",time()));
                long pause=source.s("adapter").equals("template")||page.finished()?0:Auth.epoch()+1;
                D saved=harvest.step(task,"fetchBatches",batch+1,"fetchedCount",fetched,"nextCursor",page.cursor(),
                    "estimatedTotal",page.finished()?fetched:null,"truncated",page.truncated(),"observation",page.observation(),"next",pause,
                    "leaseId","","leaseUntil",0,"autoRetries",0,"checkpoint",checkpoint(batch+1,0,fetched));
                if(page.finished())saved=saved.with("phase","GOVERNING","progress",40,"phaseProgress",0);
                if(task.s("status").equals("STOPPING"))harvest.finish(saved,"STOPPED");else harvest.save(saved);
                return null;
            });
        }catch(RuntimeException e){
            LiveSources.Failure failure=e instanceof LiveSources.Failure f?f:LiveSources.fail("IMPORT_OR_FETCH_ERROR","Unable to read or store the authorized source batch.");
            store.tx(()->{
                D task=store.require("tasks",lease.s("taskId"));
                if(!task.s("leaseId").equals(lease.s("leaseId")))return null;
                if(task.s("status").equals("STOPPING")){harvest.finish(task,"STOPPED");return null;}
                long delay=failure.waitSeconds==0?0:Math.max(failure.waitSeconds,1L<<task.n("autoRetries"));
                long after=delay==0?0:Auth.epoch()+delay;
                D failed=task.with("errorCode",failure.code,"errorMessage",failure.getMessage(),"observation",failure.observation,
                    "retryAfter",after,"leaseId","","leaseUntil",0);
                if(delay>0&&task.n("autoRetries")<4)harvest.save(harvest.step(failed,"autoRetries",task.n("autoRetries")+1,"next",after));
                else harvest.finish(failed,"FAILED","failedCount",1);
                return null;
            });
        }
        return true;
    }
    private static D checkpoint(long fetchedBatches,long governedBatches,long count){
        return d("batchNo",governedBatches,"fetchedBatches",fetchedBatches,"records",count,"cursorSaved",true,"savedAt",time());
    }
    private boolean upgradeLegacy(D task){
        if(task.s("rawObject").isBlank())throw ApiError.unavailable();
        List<D> raw=readBatch(task.s("rawObject"));
        return store.tx(()->{
            D locked=store.require("tasks",task.s("taskId"));
            if(locked.n("version")!=task.n("version"))return true;
            String id=Harvest.batchId(task.s("taskId"),0);
            store.save("harvestBatches",id,d("taskId",task.s("taskId"),"batchNo",0,"rawObject",task.s("rawObject"),
                "rowCount",raw.size(),"skipRecords",Math.min(raw.size(),task.n("processedCount")),
                "recordVersions",task.rows("recordVersions"),"errors",task.rows("errors")));
            harvest.save(harvest.step(task,"fetchBatches",1,"governBatch",0,"indexBatch",0,"phase","GOVERNING"));return true;
        });
    }
    private boolean govern(){
        D task=nextTask("GOVERNING","INDEXING");
        if(task==null)return false;
        try{
            if(task.s("status").equals("STOPPING"))return store.tx(()->{
                D current=store.require("tasks",task.s("taskId"));
                if(current.n("version")==task.n("version"))harvest.finish(current,"STOPPED");return true;
            });
            if(task.n("fetchBatches")==0)return upgradeLegacy(task);
            if(task.n("governBatch")<task.n("fetchBatches"))return processBatch(task);
            return awaitIndex(task);
        }catch(RuntimeException error){
            store.tx(()->{
                D latest=store.require("tasks",task.s("taskId"));
                if(latest.n("version")==task.n("version"))
                    harvest.finish(latest,"FAILED","errorCode","BATCH_PROCESSING","errorMessage","The batch did not commit. Resume from the last saved checkpoint.","failedCount",1);
                return null;
            });
            return true;
        }
    }
    private boolean processBatch(D task){
        long no=task.n("governBatch");
        String taskId=task.s("taskId"),batchId=Harvest.batchId(taskId,no);
        D batch=store.require("harvestBatches",batchId);
        List<D> data=readBatch(batch.s("rawObject"));
        if(batch.containsKey("digest")&&!batch.s("digest").equals(signature(data)))throw ApiError.unavailable();
        return store.tx(()->{
            D latest=store.require("tasks",taskId);
            if(latest.n("version")!=task.n("version"))return true;
            D source=harvest.source(task.s("sourceId"));governance.ensureKeys();
            var batchGovernance=new Governance(store,records,store.localInstitutions());
            List<D> versions=new ArrayList<>(batch.rows("recordVersions")),errors=new ArrayList<>(batch.rows("errors"));
            long previousUnclassified=harvest.unclassified(task);
            Map<String,Long> counts=new HashMap<>();
            long examined=0,maxStamp=task.n("sourceWatermark");
            for(int row=(int)batch.n("skipRecords");row<data.size();row++){
                D raw=data.get(row);examined++;
                if(!inScope(raw,task.o("scope"))){counts.merge("FILTERED",1L,Long::sum);continue;}
                String id=batchId+":"+row,ref=batch.s("rawObject")+"#"+row;
                Governance.Outcome result=batchGovernance.process(raw,source,ref,null,"","","",d());
                counts.merge(result.action(),1L,Long::sum);
                if(result.indexed())versions.add(result.record().select("achievementId","version"));
                if(result.issue()!=null){
                    if(result.issue().rows("warnings").stream().anyMatch(w->w.s("code").equals("UNCLASSIFIED")))
                        counts.merge("UNCLASSIFIED",1L,Long::sum);
                    String status=result.action().equals("QUARANTINED")?"QUARANTINED":"PENDING_REVIEW";
                    store.save("governance",id,result.issue().with("id",id,"taskId",taskId,"recordId",id,"sourceId",source.s("sourceId"),
                        "status",status,"candidate",raw,"rawRef",ref,"version",1,"updatedAt",time(),
                        "achievementId",result.record()==null?null:result.record().s("achievementId")));
                    if(status.equals("QUARANTINED"))errors.add(d("recordId",id,"stage","GOVERNING","errorCode","QUALITY_QUARANTINED","message",result.issue().s("reason")));
                    else counts.merge("REVIEW",1L,Long::sum);
                }
                if(!result.action().equals("QUARANTINED"))maxStamp=Math.max(maxStamp,Governance.sourceTime(raw));
            }
            boolean last=no+1==task.n("fetchBatches");
            long considered=task.n("processedCount")+examined,cursor=no+1;
            long phaseProgress=100*cursor/task.n("fetchBatches");
            store.save("harvestBatches",batchId,batch.with("recordVersions",versions,"errors",errors,"processedAt",time()));
            D update=harvest.step(task,"status","RUNNING","phase",last?"INDEXING":"GOVERNING","processedCount",considered,
                "governBatch",cursor,"progress",40+phaseProgress*40/100,"phaseProgress",last?0:phaseProgress,
                "checkpoint",checkpoint(task.n("fetchBatches"),cursor,considered),"sourceWatermark",maxStamp,
                "acceptedCount",task.n("acceptedCount")+versions.size()-batch.rows("recordVersions").size());
            for(var counter:Map.of("INSERTED","insertedCount","UPDATED","updatedCount","LINKED","linkedCount","UNCHANGED","unchangedCount",
                "STALE","staleCount","QUARANTINED","quarantinedCount","FILTERED","filteredCount","REVIEW","reviewCount").entrySet())
                update.put(counter.getValue(),task.n(counter.getValue())+counts.getOrDefault(counter.getKey(),0L));
            update.put("unclassifiedCount",previousUnclassified+counts.getOrDefault("UNCLASSIFIED",0L));
            update.put("mergedCount",update.n("linkedCount"));
            harvest.save(update);return true;
        });
    }
    private boolean awaitIndex(D task){
        long batchNo=task.n("indexBatch");
        if(batchNo>=task.n("fetchBatches"))return store.tx(()->{
            D latest=store.require("tasks",task.s("taskId"));
            if(latest.n("version")!=task.n("version"))return true;
            if(task.n("quarantinedCount")==0){
                D prior=store.find("watermarks",task.s("scopeKey"));
                long previous=prior==null?0:prior.n("sourceWatermark");
                if(!task.b("truncated")){
                    store.save("watermarks",task.s("scopeKey"),d("sourceWatermark",Math.max(previous,task.n("sourceWatermark")),
                        "confirmedAt",time(),"hasBacklog",false,"resumeCursor","","resumeOffset",0));
                }else{
                    String nextCursor=task.s("nextCursor");
                    long resumeOffset=0;
                    try{if(nextCursor.matches("\\d+"))resumeOffset=Long.parseLong(nextCursor);}catch(NumberFormatException ignored){}
                    store.save("watermarks",task.s("scopeKey"),d("sourceWatermark",previous,
                        "confirmedAt",prior==null?null:prior.get("confirmedAt"),
                        "hasBacklog",true,"resumeCursor",nextCursor,"resumeOffset",resumeOffset,"backlogUpdatedAt",time()));
                }
            }
            harvest.finish(task,"SUCCEEDED","errorCode",null,"errorMessage",null,"hasBacklog",task.b("truncated"));return true;
        });
        D batch=store.require("harvestBatches",Harvest.batchId(task.s("taskId"),batchNo));
        List<D> versions=batch.rows("recordVersions");
        boolean pending=false,failed=false;
        var missing=new ArrayList<D>();
        var acks=store.findMany("indexAcks",versions.stream().map(v->v.s("achievementId")).toList());
        var pendingKeys=versions.stream().filter(v->{
            D ack=acks.get(v.s("achievementId"));
            return ack==null||ack.n("version")<v.n("version");
        }).map(v->v.s("achievementId")+":"+v.n("version")).toList();
        var deadEvents=store.findMany("indexDead",pendingKeys);
        var queued=store.findMany("indexEvents",pendingKeys);
        for(D version:versions){
            D ack=acks.get(version.s("achievementId"));
            if(ack!=null&&ack.n("version")>=version.n("version"))continue;
            pending=true;
            String key=version.s("achievementId")+":"+version.n("version");
            if(deadEvents.containsKey(key))failed=true;
            else if(!queued.containsKey(key))missing.add(version.with("eventId",key,"createdAt",time()));
        }
        if(!failed&&!missing.isEmpty())return store.tx(()->{
            for(D event:missing){
                String key=event.s("eventId");
                D ack=store.find("indexAcks",event.s("achievementId"));
                if((ack==null||ack.n("version")<event.n("version"))&&store.find("indexEvents",key)==null&&store.find("indexDead",key)==null)
                    store.save("indexEvents",key,event);
            }
            return true;
        });
        if(pending&&!failed)return false;
        final boolean dead=failed;
        return store.tx(()->{
            D latest=store.require("tasks",task.s("taskId"));
            if(latest.n("version")!=task.n("version"))return true;
            if(dead)harvest.finish(task,"FAILED","errorCode","INDEX_TIMEOUT","errorMessage","Search indexing could not be confirmed.","failedCount",1);
            else{
                long indexed=task.n("indexedCount")+versions.size(),pct=100*(batchNo+1)/task.n("fetchBatches");
                harvest.save(harvest.step(task,"indexBatch",batchNo+1,"indexedCount",indexed,"progress",80+19*pct/100,"phaseProgress",pct));
            }
            return true;
        });
    }
    boolean indexOne(){
        List<D> events=store.due(Auth.epoch(),100);
        if(events.isEmpty())return false;
        var writes=new LinkedHashMap<String,Index.Mutation>();
        var recordsById=store.findMany("achievements",events.stream().map(e->e.s("achievementId")).toList());
        for(D event:events){
            String id=event.s("achievementId");
            Index.Mutation prior=writes.get(id);
            D record=prior==null?recordsById.get(id):prior.record();
            if(Records.visible(record))writes.put(id,new Index.Mutation(id,record.n("version"),record));
            else writes.put(id,new Index.Mutation(id,Math.max(event.n("version")+1,prior==null?record==null?1:record.n("version"):prior.version()),null));
        }
        Set<String> result;
        try{result=index.apply(new ArrayList<>(writes.values()));}catch(ApiError error){result=Set.of();}
        final Set<String> applied=result;
        store.tx(()->{
            for(D event:events){
                String key=event.s("eventId"),id=event.s("achievementId");D latest=store.find("indexEvents",key);
                if(latest==null||latest.n("attempts")!=event.n("attempts"))continue;
                if(applied.contains(id)){
                    long version=writes.get(id).version();
                    D ack=store.find("indexAcks",id);
                    if(ack==null||version>=ack.n("version"))store.save("indexAcks",id,d("version",version,"updatedAt",time()));
                    store.delete("indexEvents",key);store.delete("indexDead",key);
                }else{
                    long attempts=latest.n("attempts")+1;
                    if(attempts>=5){store.save("indexDead",key,latest.with("attempts",attempts));store.delete("indexEvents",key);}
                    else store.save("indexEvents",key,latest.with("attempts",attempts,"next",Auth.epoch()+(1L<<attempts)));
                }
            }
            return null;
        });
        return true;
    }
    private boolean repairOne(){
        D next=store.after("governanceEvents","",1).stream().map(Store.Entry::value).findFirst().orElse(null);
        if(next==null)return false;
        return store.tx(()->{
            String id=next.s("id");
            D event=store.find("governanceEvents",id),row=store.find("governance",id);
            if(event==null)return true;
            if(row!=null&&row.b("resolutionPending")){
                D source=harvest.source(row.s("sourceId",store.require("tasks",row.s("taskId")).s("sourceId")));
                D raw=Records.mergePatch(row.o("candidate"),event.o("correction"));governance.ensureKeys();
                String action=event.s("decision","CORRECT"),prior=row.s("achievementId");
                D result=row.with("resolutionPending",false,"version",row.n("version")+1,"updatedAt",time());
                if(event.containsKey("expectedAchievementVersion")){
                    D latest=store.find("achievements",prior);
                    if(latest==null||latest.n("version")!=event.n("expectedAchievementVersion")){
                        store.save("governance",id,result.with("reason","The record changed during review. Check the latest record and retry."));
                        store.delete("governanceEvents",id);
                        return true;
                    }
                }
                var outcome=governance.process(raw,source,row.s("rawRef"),event.s("actor"),action,event.s("targetAchievementId"),prior,event.o("correction"));
                if(outcome.record()!=null){
                    String idAfter=outcome.record().s("achievementId");
                    result=result.with("status","RESOLVED","achievementId",idAfter,"previousAchievementId",prior,
                        "resolvedDecision",action,"candidate",raw,"indexVersion",outcome.record().n("version"),"indexedChange",outcome.indexed());
                }else result=result.with("reason",outcome.issue()==null?"The record did not change.":outcome.issue().s("reason"));
                store.save("governance",id,result);
            }
            store.delete("governanceEvents",id);return true;
        });
    }
    public boolean data(){
        if(settings.jobId().equals("outbox"))return indexOne()|changes.processOne()|repairOne()|IndexReconciliation.run(store,index);
        return indexOne()|govern()|(settings.jobId().isBlank()&&(changes.processOne()|repairOne()|IndexReconciliation.run(store,index)));
    }
    public boolean done(){
        if(settings.jobId().isBlank()||settings.jobId().equals("outbox"))return false;
        D t=store.find("tasks",settings.jobId());
        return t==null||Harvest.TERMINAL.contains(t.s("status"))||
            settings.role()==Settings.Role.CRAWL_EXECUTOR&&!Set.of("WAITING","FETCHING").contains(t.s("phase"));
    }
}
