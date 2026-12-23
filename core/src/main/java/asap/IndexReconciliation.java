package asap;

import java.util.*;
import static asap.Json.*;

/** Cross-checks the actual projection, then queues repairs through the same versioned outbox. */
final class IndexReconciliation {
    private static final int PAGE=100;
    private static final String STATE="index-reconciliation";
    private static final Set<String> ACTIVE=Set.of("CATALOG","INDEX","VERIFYING");
    static D status(Store store){
        D run=store.find("meta",STATE);
        return run==null?d("status","IDLE"):run;
    }
    static D start(Store store,String actor){
        D current=status(store);
        if(ACTIVE.contains(current.s("status")))throw ApiError.conflict("Index reconciliation is already running.");
        D run=d("id",id("IX"),"status","CATALOG","actor",actor,"cursor","","revision",1,"catalogChecked",0,"indexChecked",0,
            "queuedRepairs",0,"completedRepairs",0,"failedRepairs",0,"startedAt",time(),"startedEpoch",Auth.epoch());
        store.save("meta",STATE,run);return run;
    }
    private record Repair(String id,long version){}
    static boolean run(Store store,Index index){
        D job=status(store);
        if(!ACTIVE.contains(job.s("status"))){
            if(!Settings.on("ASAP_INDEX_RECONCILE_DAILY",false)||job.n("startedEpoch")+86400>Auth.epoch())return false;
            return store.tx(()->{
                if(!ACTIVE.contains(status(store).s("status"))&&status(store).n("startedEpoch")+86400<=Auth.epoch())start(store,null);
                return true;
            });
        }
        try{
            String phase=job.s("status"),cursor=job.s("cursor"),after=cursor;
            long checked=0,completed=0,failed=0;
            var repairs=new ArrayList<Repair>();
            boolean end;
            if(phase.equals("CATALOG")){
                var page=store.after("achievements",cursor,PAGE);
                var visible=page.stream().filter(e->Records.visible(e.value())).toList();
                var projected=visible.isEmpty()?Map.<String,Index.Projection>of():index.versions(visible.stream().map(Store.Entry::id).toList());
                for(var entry:page){
                    after=entry.id();checked++;
                    if(!Records.visible(entry.value()))continue;
                    var known=projected.get(entry.id());long version=entry.value().n("version");
                    if(known==null||known.withdrawn()||known.version()<version)repairs.add(new Repair(entry.id(),version));
                }
                end=page.size()<PAGE;
            }else if(phase.equals("INDEX")){
                var page=index.after(cursor,PAGE);
                for(var item:page){
                    after=item.id();checked++;
                    D record=store.find("achievements",item.id());
                    if(!item.withdrawn()&&!Records.visible(record))repairs.add(new Repair(item.id(),item.version()));
                }
                end=page.size()<PAGE;
            }else{
                String base=job.s("id")+":";
                var page=store.after("indexReconcileItems",cursor.isEmpty()?base:cursor,PAGE);
                var settled=new ArrayList<D>();
                end=page.size()<PAGE;
                for(var item:page){
                    if(!item.id().startsWith(base)){end=true;break;}
                    String event=item.value().s("eventId");
                    if(store.find("indexEvents",event)!=null){end=false;break;}
                    if(store.find("indexDead",event)!=null)failed++;else settled.add(item.value());
                    after=item.id();
                }
                if(!end&&cursor.equals(after))return false;
                if(!settled.isEmpty()){
                    var actual=index.versions(settled.stream().map(row->row.s("achievementId")).distinct().toList());
                    for(D item:settled){
                        String id=item.s("achievementId");D catalog=store.find("achievements",id);
                        var projection=actual.get(id);
                        boolean verified=Records.visible(catalog)?
                            projection!=null&&!projection.withdrawn()&&projection.version()>=item.n("version"):
                            projection==null||projection.withdrawn();
                        if(verified)completed++;else failed++;
                    }
                }
            }
            final String nextCursor=after;
            final long amount=checked,verified=completed,errors=failed;
            final boolean finished=end;
            return store.tx(()->{
                D current=status(store);
                if(!current.s("id").equals(job.s("id"))||current.n("revision")!=job.n("revision"))return true;
                long queued=job.n("queuedRepairs");
                for(Repair repair:repairs){
                    D record=store.find("achievements",repair.id());
                    long version=Math.max(repair.version(),record==null?0:record.n("version"));
                    String event=repair.id()+":"+version;
                    String marker=job.s("id")+":"+event;
                    if(store.find("indexReconcileItems",marker)!=null)continue;
                    if(store.find("indexEvents",event)==null)store.save("indexEvents",event,d("eventId",event,"achievementId",repair.id(),"version",version,"createdAt",time()));
                    store.delete("indexDead",event);
                    store.save("indexReconcileItems",marker,d("eventId",event,"achievementId",repair.id(),"version",version));queued++;
                }
                String next=finished?switch(phase){
                    case "CATALOG"->"INDEX";case "INDEX"->"VERIFYING";
                    default->job.n("failedRepairs")+errors==0?"SUCCEEDED":"FAILED";
                }:phase;
                D update=job.with("status",next,"cursor",finished?"":nextCursor,"revision",job.n("revision")+1,"queuedRepairs",queued,
                    "catalogChecked",job.n("catalogChecked")+(phase.equals("CATALOG")?amount:0),"indexChecked",job.n("indexChecked")+(phase.equals("INDEX")?amount:0),
                    "completedRepairs",job.n("completedRepairs")+verified,"failedRepairs",job.n("failedRepairs")+errors);
                if(!ACTIVE.contains(next))update.put("finishedAt",time());
                store.save("meta",STATE,update);return true;
            });
        }catch(ApiError e){
            return store.tx(()->{
                D current=status(store);
                if(current.s("id").equals(job.s("id"))&&current.n("revision")==job.n("revision"))
                    store.save("meta",STATE,job.with("status","FAILED","message","The projection could not be checked. Retry after the service recovers.","finishedAt",time()));
                return true;
            });
        }
    }
    private IndexReconciliation(){}
}
