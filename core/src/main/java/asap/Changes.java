package asap;

import java.util.*;
import static asap.Json.*;
import static asap.Wire.Result.*;

public final class Changes {
    final Store store;
    final Records records;
    final Evidence evidence;
    final Auth auth;
    Changes(Store store,Records records,Evidence evidence,Auth auth){this.store=store;this.records=records;this.evidence=evidence;this.auth=auth;}
    private static D brief(D d){return d.select("applicationId","changeType","scholarId","achievementId","status","submittedAt","version");}
    private D require(Wire.Call c,boolean admin){
        D a=store.require("changes",c.p.s("id"));
        if(!a.s("accountId").equals(c.account())&&!(admin&&c.admin()))throw ApiError.missing();
        return a;
    }
    private void authorized(String account,String scholar){
        records.ownedPortal(account,scholar);
    }
    private void ownedRecord(String owner,D row){
        if(!Records.hasAuthor(row,owner))throw ApiError.denied();
    }
    private Wire.Result create(Wire.Call c,boolean resubmit){
        return store.tx(()->{
            D original=resubmit?require(c,false):null;
            String scholar=original==null?Records.scholarId(c.body.s("scholarId")):original.s("scholarId");
            authorized(c.account(),scholar);
            if(original!=null){
                if(!Set.of("REJECTED","RETURNED").contains(original.s("status")))throw ApiError.conflict("This request is not available for resubmission.");
                ApiError.version(original,c.body.n("expectedVersion"));
            }
            String type=original==null?c.body.s("changeType"):original.s("changeType"),
                id=original==null?Json.id("CA"):original.s("applicationId"),
                target=original==null?c.body.s("achievementId"):original.s("achievementId"),
                kind=original==null?c.body.s("achievementType"):original.s("achievementType");
            Long targetVersion=null;
            D before=null;
            if(type.equals("CORRECTION")){
                before=records.achievement(target);ownedRecord(scholar,before);
                targetVersion=resubmit?c.body.n("expectedAchievementVersion"):c.body.n("expectedVersion");
                if(targetVersion!=before.n("version"))throw ApiError.of(40902,"The achievement changed. Refresh it first.");
                kind=before.s("type");
            }else{
                if(!target.isBlank())throw ApiError.of(40002,"A new record cannot specify an existing record ID.");
                if(!Records.TYPES.contains(kind))throw ApiError.of(40002,"Choose a record type.");
            }
            D content=Records.reviewPatch(c.body.o("changeContent"),kind);
            if(type.equals("CREATE")&&(content.s("title").isBlank()||content.o(kind.toLowerCase(Locale.ROOT)).isEmpty()))
                throw ApiError.of(40002,"Enter the title and type-specific record fields.");
            if(kind.equals("PAPER"))content=Records.paperYearPatch(content,before);
            var files=evidence.materials(c.account(),scholar,c.body.ids("materialIds"),original==null?"":id);
            D r=d("applicationId",id,"changeType",type,"achievementId",target.isBlank()?null:target,"scholarId",scholar,
                "accountId",c.account(),"achievementType",kind,"changeContent",content,"statement",c.body.s("statement"),
                "materialIds",files.stream().map(x->x.s("materialId")).toList(),"status","PENDING_REVIEW","submittedAt",time(),
                "reviewSyncStatus","NONE","expectedAchievementVersion",targetVersion,"version",original==null?1:original.n("version")+1,
                "reviewBaseContent",before==null?null:Records.detail(before).select(content.keySet().toArray(String[]::new)).with("title",before.s("title")));
            evidence.attach(files,id);store.save("changes",id,r);auth.audit(c,resubmit?"CHANGE_RESUBMIT":"CHANGE_CREATE","CHANGE_APPLICATION",id,"SUCCESS");
            return resubmit?ok(brief(r)):at(201,brief(r),"/api/v1/change-applications/"+id);
        });
    }
    private Wire.Result review(Wire.Call c){
        return store.tx(()->{
            D row=require(c,true);
            if(row.s("accountId").equals(c.account()))throw ApiError.denied();
            if(!row.s("status").equals("PENDING_REVIEW"))throw ApiError.conflict("The request is no longer awaiting review.");
            ApiError.version(row,c.body.n("expectedVersion"));
            String decision=c.body.s("decision"),comment=c.body.s("comment").strip();
            if(!decision.equals("APPROVE")&&comment.isBlank())throw ApiError.of(40002,"Add a reason for the decision.");
            String reviewedMatches="";
            if(decision.equals("APPROVE")&&row.s("changeType").equals("CREATE")){
                D content=row.o("changeContent");
                String kind=row.s("achievementType");
                D candidate=content.with("type",kind,"title",clean(content.s("title"),700),
                    "year",Records.publicationYear(content,content.o(kind.toLowerCase(Locale.ROOT))),
                    "source",d("name","Researcher submission"),"isSimulated",false);
                reviewedMatches=records.reviewMatches(candidate,null);
                if(!reviewedMatches.isEmpty()&&comment.isBlank())
                    throw ApiError.conflict("A record with the same title and year exists. Check it and explain why both should be kept, or return this request.");
            }
            String id=row.s("applicationId"),rid=id("R"),st=switch(decision){case "APPROVE"->"APPROVED";case "RETURN"->"RETURNED";default->"REJECTED";};
            D next=row.with("status",st,"reviewSyncStatus",decision.equals("APPROVE")?"PENDING":"APPLIED","reviewComment",comment,
                "reviewedAt",time(),"version",row.n("version")+1);
            store.save("changes",id,next);
            store.save("changeReviews",rid,d("reviewId",rid,"applicationId",id,"decision",decision,"reviewerAccountId",c.account(),"comment",comment,
                "reviewedAt",time(),"sequence",next.n("version")));
            if(decision.equals("APPROVE"))store.save("changeEvents",id,d("applicationId",id,"actor",c.account(),"version",next.n("version"),
                "reviewedMatches",reviewedMatches));
            else Records.notify(store,row.s("accountId"),"ACHIEVEMENT_REVIEWED","Record request "+st.toLowerCase(Locale.ROOT)+" (request "+id+")",null,id);
            auth.audit(c,"CHANGE_REVIEW","CHANGE_APPLICATION",id,decision);
            D payload=brief(next).with("reviewId",rid,"decision",decision,"reviewSyncStatus",next.s("reviewSyncStatus"));
            return decision.equals("APPROVE")?at(202,payload,"/api/v1/change-applications/"+id):ok(payload);
        });
    }
    boolean pendingEvent(){return !store.all("changeEvents").isEmpty();}
    boolean processOne(){
        return store.tx(()->{
            var work=store.all("changeEvents");if(work.isEmpty())return false;
            D event=work.get(0);String id=event.s("applicationId");D row=store.find("changes",id);
            if(row==null||!row.s("status").equals("APPROVED")||row.n("version")!=event.n("version")){store.delete("changeEvents",id);return true;}
            try{
                String sid=row.s("scholarId"),target=row.s("achievementId");
                authorized(row.s("accountId"),sid);
                D patch=Records.reviewPatch(row.o("changeContent"),row.s("achievementType"));
                D raw=patch.with("type",row.s("achievementType"));
                if(target.isBlank()){
                    var person=records.scholar(sid);
                    if(raw.rows("authors").isEmpty())raw.put("authors",List.of(d("scholarId",sid,"name",person.s("name"))));
                    else if(raw.rows("authors").stream().noneMatch(a->a.s("scholarId").equals(sid)))throw ApiError.denied();
                    raw.put("source",d("name","Researcher submission","collectedAt",time(),"recordUrl",raw.o("source").get("recordUrl")));
                }else{
                    D before=records.achievement(target);ownedRecord(sid,before);
                    if(before.n("version")!=row.n("expectedAchievementVersion"))throw ApiError.of(40902,"The record changed after submission.");
                }
                D result=records.publishReviewed(raw,target.isBlank()?null:target,event.s("actor"),event.s("reviewedMatches")).record();
                if(!target.isBlank())records.protectReview(result.s("achievementId"),patch);
                store.save("changes",id,row.with("achievementId",result.s("achievementId"),"publishedVersion",result.n("version"),
                    "reviewSyncStatus","APPLIED","status","APPLIED","version",row.n("version")+1));
                Records.notify(store,row.s("accountId"),"ACHIEVEMENT_UPDATED","Record published: "+result.s("title")+" (request "+id+")",null,id);
            }catch(ApiError e){
                if(e.status()>=500)throw e;
                store.save("changes",id,row.with("status","RETURNED","reviewSyncStatus","FAILED","reviewComment",e.getMessage(),"version",row.n("version")+1));
                Records.notify(store,row.s("accountId"),"ACHIEVEMENT_REVIEWED","Record request returned for changes",null,id);
            }
            store.delete("changeEvents",id);return true;
        });
    }
    private String indexStatus(D request){
        long version=request.n("publishedVersion");
        if(version==0)return "NONE";
        String record=request.s("achievementId"),event=record+":"+version;
        D acknowledged=store.find("indexAcks",record);
        if(acknowledged!=null&&acknowledged.n("version")>=version)return "APPLIED";
        if(store.find("indexEvents",event)!=null)return "PENDING";
        return store.find("indexDead",event)!=null?"FAILED":"APPLIED";
    }
    private D applications(Wire.Call c,boolean admin){
        D q=c.q;
        String scholar=Records.scholarId(q.s("scholarId")),search=admin?q.s("q").strip():"";
        var requests=store.all("changes").stream().filter(a->admin?
            (q.s("status").isBlank()||a.s("status").equals(q.s("status")))&&
            (q.s("changeType").isBlank()||a.s("changeType").equals(q.s("changeType"))):
            a.s("accountId").equals(c.account())&&(scholar.isBlank()||a.s("scholarId").equals(scholar)))
            .sorted(Comparator.comparing((D a)->a.s("submittedAt")).reversed().thenComparing(a->a.s("applicationId"))).toList();
        // Earlier corrections only saved the original values of edited fields.
        var legacy=store.findMany("achievements",requests.stream().filter(a->a.s("changeType").equals("CORRECTION")&&
            a.o("reviewBaseContent").s("title").isBlank()&&a.o("changeContent").s("title").isBlank())
            .map(a->a.s("achievementId")).filter(id->!id.isBlank()).distinct().toList());
        Map<String,D> people=search.isEmpty()?Map.of():store.findMany("scholars",
            requests.stream().map(a->a.s("scholarId")).distinct().toList());
        var results=new ArrayList<D>();
        for(D request:requests){
            D prior=legacy.get(request.s("achievementId")),person=people.get(request.s("scholarId"));
            String original=request.o("reviewBaseContent").s("title",Records.visible(prior)?prior.s("title"):"");
            String title=request.o("changeContent").s("title",original);
            if(!search.isEmpty()&&!includes(title,search)&&!includes(original,search)&&!includes(request.s("applicationId"),search)
                &&!includes(request.s("scholarId"),search)&&!(Records.visible(person)&&includes(person.s("name"),search)))continue;
            results.add(brief(request).with("title",title,"reviewSyncStatus",request.s("reviewSyncStatus")));
        }
        return Records.page(results,q);
    }
    Wire.Result run(Wire.Call c){
        return switch(c.op){
            case "createChangeApplication"->create(c,false);
            case "resubmitChangeApplication"->create(c,true);
            case "reviewChangeApplication"->review(c);
            case "listMyChangeApplications"->ok(applications(c,false));
            case "getChangeApplication"->{
                D x=require(c,true);
                yield ok(brief(x).with("changeContent",x.o("changeContent"),"statement",x.s("statement"),"achievementType",x.s("achievementType"),
                    "materialIds",x.ids("materialIds"),"reviewComment",x.get("reviewComment"),"reviewedAt",x.get("reviewedAt"),
                    "reviewSyncStatus",x.s("reviewSyncStatus"),"indexSyncStatus",indexStatus(x),
                    "reviewBaseContent",x.get("reviewBaseContent"),"expectedAchievementVersion",x.get("expectedAchievementVersion"),
                    "materials",evidence.publishedMaterials(x.ids("materialIds")),
                    "reviewHistory",store.all("changeReviews").stream().filter(i->i.s("applicationId").equals(x.s("applicationId")))
                        .sorted(Comparator.comparingLong(i->i.n("sequence"))).toList(),
                    "allowedActions",Set.of("RETURNED","REJECTED").contains(x.s("status"))&&x.s("accountId").equals(c.account())?List.of("RESUBMIT"):List.of()));
            }
            case "listAdminChangeApplications"->ok(applications(c,true));
            case "listAuditLogs"->{
                String opId=c.q.s("operatorId",c.q.s("actorAccountId")).strip();
                long fromMs=parseRangeBound(c.q.s("createdFrom"),false),toMs=parseRangeBound(c.q.s("createdTo"),true);
                var filtered=store.all("audit").stream()
                    .filter(a->opId.isBlank()||a.s("operatorId",a.s("actorAccountId")).equals(opId))
                    .filter(a->List.of("targetType","action","targetId","result").stream().allMatch(k->c.q.s(k).isBlank()||a.s(k).equals(c.q.s(k))))
                    .filter(a->{
                        if(fromMs<=0&&toMs<=0)return true;
                        long ts=Governance.sourceTime(d("updatedAt",a.s("createdAt")));
                        return ts>0&&(fromMs<=0||ts>=fromMs)&&(toMs<=0||ts<=toMs);
                    })
                    .sorted(Comparator.comparing((D a)->a.s("createdAt")).reversed().thenComparing(Comparator.comparing((D a)->a.s("logId")).reversed()))
                    .map(a->a.with("operatorId",a.get("operatorId")!=null?a.get("operatorId"):a.get("actorAccountId"),
                        "operatorRole",a.s("operatorRole",a.s("actorRole","SYSTEM"))))
                    .toList();
                yield ok(Records.page(filtered,c.q));
            }
            default->throw ApiError.missing();
        };
    }
    static long parseRangeBound(String raw,boolean endOfDay){
        String v=raw==null?"":raw.strip();
        if(v.isBlank())return 0;
        if(v.matches("\\d{4}-\\d{2}-\\d{2}")){
            long start=Governance.sourceTime(d("updatedAt",v));
            return start>0?(endOfDay?start+86_400_000L-1:start):0;
        }
        long ts=Governance.sourceTime(d("updatedAt",v));
        return ts>0?ts:0;
    }
}
