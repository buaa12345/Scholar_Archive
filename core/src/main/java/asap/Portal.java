package asap;

import java.util.*;
import static asap.Json.*;
import static asap.Wire.Result.*;

public final class Portal {
    final Store store;
    final Records records;
    final Evidence proof;
    final Auth auth;
    static final Set<String> ACTIVE=Set.of("SUBMITTED","PENDING_REVIEW","RETURNED","APPEALING");
    static final String DRAFT_FLAG="createdProfileAccountId";
    Portal(Store store,Records records,Evidence proof,Auth auth){this.store=store;this.records=records;this.proof=proof;this.auth=auth;}
    private D owned(String id,Wire.Call c,boolean admin){
        D doc=store.require("claims",id);
        if(!c.account().equals(doc.s("accountId"))&&!(admin&&c.admin()))throw ApiError.missing();
        return doc;
    }
    private static D receipt(D r){return r.select("claimId","scholarId","portalId","status","version","submittedAt");}
    private D brief(D r){return receipt(r).with("scholarName",r.s("scholarName"),"maskedEmail",r.get("maskedEmail"),"appealCount",r.n("appealCount"),"updatedAt",r.s("updatedAt"));}
    private static boolean creation(D c){return c.s("kind").equals("PROFILE_CREATION");}
    private static void requireStatus(D doc,String expected){if(!doc.s("status").equals(expected))throw ApiError.conflict("This action is not available for the current status.");}
    private boolean canAppeal(D claim,Wire.Call c){
        D p=store.find("portals",claim.s("portalId"));
        return c.account().equals(claim.s("accountId"))&&claim.s("status").equals("REJECTED")&&claim.n("appealCount")==0&&
            claim.n("appealUntil")>Auth.epoch()&&p!=null&&!p.s("bindingStatus").equals("CLAIMED");
    }
    private D detail(D c,Wire.Call call){
        var actions=new ArrayList<String>();
        if(c.s("accountId").equals(call.account())&&c.s("status").equals("RETURNED"))actions.add("RESUBMIT");
        if(canAppeal(c,call))actions.add("APPEAL");
        var history=store.all("claimReviews").stream().filter(r->r.s("claimId").equals(c.s("claimId"))).sorted(Comparator.comparingLong(r->r.n("sequence"))).toList();
        D appeal=store.find("appeals",c.s("claimId"));
        var attached=new ArrayList<>(c.ids("materialIds"));
        if(appeal!=null)attached.addAll(appeal.ids("materialIds"));
        String statement=c.s("statement");if(call.admin()&&appeal!=null)statement+="\n\nAppeal reason: "+appeal.s("reason");
        D orcid=store.find("proof",c.s("orcidVerificationId"));
        return brief(c).with("materials",proof.publishedMaterials(attached.stream().distinct().toList()),"representativeAchievementIds",c.ids("representativeAchievementIds"),
            "statement",statement,"reviewedAt",c.get("reviewedAt"),"reviewComment",c.get("reviewComment"),"reviewHistory",history,
            "emailVerified",store.find("proof",c.s("emailVerificationId"))!=null,"verifiedOrcid",orcid==null?null:orcid.s("orcid"),
            "appealDeadline",c.n("appealUntil")==0?null:time(c.n("appealUntil")*1000),"canAppeal",canAppeal(c,call),
            "reviewSyncStatus",c.s("reviewSyncStatus","NONE"),"allowedActions",actions);
    }
    private D myDraft(String account){return store.all("scholars").stream().filter(s->s.s(DRAFT_FLAG).equals(account)).findFirst().orElse(null);}
    private D newProfileSummary(D s){return s.select("scholarId","name","title").with("institutions",records.refs("institutions","institutionId",s.get("institutionIds")),
        "fields",records.refs("fields","fieldId",s.get("fieldIds")));}
    private D draftView(D s){
        if(s==null)return null;D c=store.find("claims",s.s("profileCreationClaimId"));
        return newProfileSummary(s).with("email",s.ids("verificationEmails").get(0),"draftVersion",s.n("draftVersion"),"status",c==null?"DRAFT":c.s("status"),
            "claimId",c==null?null:c.s("claimId"),"claimVersion",c==null?null:c.n("version"),"isPublished",Records.visible(s));
    }
    private D saveDraft(Wire.Call c){
        return store.tx(()->{
            D old=myDraft(c.account()); D claim=old==null?null:store.find("claims",old.s("profileCreationClaimId"));
            if(old!=null&&(Records.visible(old)||claim!=null&&!claim.s("status").equals("RETURNED")))throw ApiError.conflict("This profile draft is already submitted or published.");
            if(old!=null&&c.body.n("expectedVersion")!=old.n("draftVersion")||old==null&&c.body.containsKey("expectedVersion"))throw ApiError.of(40902,"The draft changed. Refresh first.");
            String name=clean(c.body.s("name"),150),email=lower(c.body.s("email"));if(name.isBlank())throw ApiError.field("name","Enter a researcher name.");
            var inst=c.body.ids("institutionIds");var fields=c.body.ids("fieldIds");
            if(inst.stream().anyMatch(x->store.find("institutions",x)==null)||fields.stream().anyMatch(x->store.find("fields",x)==null))
                throw ApiError.of(40002,"Unknown institution or research field.");
            String sid=old==null?id("S-"):old.s("scholarId");
            D s=(old==null?d():old).with("scholarId",sid,DRAFT_FLAG,c.account(),"draftVersion",old==null?1:old.n("draftVersion")+1,
                "isPublic",false,"name",name,"title",clean(c.body.s("title"),120),"institutionIds",inst,"fieldIds",fields,"verificationEmails",List.of(email),"updatedAt",time());
            store.save("scholars",sid,s);return draftView(s);
        });
    }
    private void ensureDistinct(D scholar,String email){
        if(!scholar.ids("verificationEmails").contains(email))throw ApiError.of(40002,"Verify the current institutional email.");
        if(store.all("scholars").stream().anyMatch(s->Records.visible(s)&&!s.s("scholarId").equals(scholar.s("scholarId"))&&s.ids("verificationEmails").contains(email)))
            throw ApiError.conflict("A profile already uses this verified email. Search for it and claim it instead.");
    }
    private Wire.Result submit(Wire.Call c,boolean newProfile,boolean replacement){
        return store.tx(()->{
            String account=c.account(),sid=Records.scholarId(newProfile?c.p.s("scholarId"):c.body.s("scholarId"));
            D s=newProfile?proof.target(sid,account):records.scholar(sid);D p=records.portal(sid);
            if(newProfile&&(Records.visible(s)||!s.s(DRAFT_FLAG).equals(account)))throw ApiError.conflict("This private profile cannot be submitted.");
            if(newProfile&&s.n("draftVersion")!=c.body.n("draftVersion"))throw ApiError.of(40902,"The profile draft changed.");
            D old=newProfile?store.find("claims",s.s("profileCreationClaimId")):replacement?owned(c.p.s("claimId"),c,false):null;
            if(old!=null){
                if(!old.s("scholarId").equals(sid)||creation(old)!=newProfile)throw ApiError.of(40002,"The selected profile cannot change.");
                requireStatus(old,"RETURNED");ApiError.version(old,c.body.n("expectedVersion"));
            }else{
                if(p!=null&&p.s("bindingStatus").equals("CLAIMED"))throw ApiError.conflict("The profile already has an approved owner.");
                var prior=store.all("claims").stream().filter(x->x.s("accountId").equals(account)).toList();
                if(prior.stream().anyMatch(x->x.s("scholarId").equals(sid)&&(ACTIVE.contains(x.s("status"))||x.n("coolingUntil")>Auth.epoch())))
                    throw ApiError.conflict("There is already an active claim for this profile.");
                if(prior.stream().filter(x->x.n("createdEpoch")>=Auth.epoch()-2592000).count()>=3)
                    throw ApiError.retry(42901,"The limit is three applications in thirty days.",3600);
            }
            List<String> works=newProfile?List.of():c.body.ids("representativeAchievementIds");
            if(!newProfile&&(works.isEmpty()||works.size()>3))throw ApiError.of(40002,"Choose one to three representative works.");
            for(String k:works)records.achievement(k);
            if(!c.body.b("consent"))throw ApiError.of(40002,"Consent is required.");
            String ref=old==null?"":old.s("claimId");
            D email=proof.proof(account,sid,c.body.s("emailVerificationId"),"EMAIL",ref);
            if(newProfile)ensureDistinct(s,email.s("email"));
            D orcid=c.body.s("orcidVerificationId").isBlank()?null:proof.proof(account,sid,c.body.s("orcidVerificationId"),"ORCID",ref);
            List<D> attachments=proof.materials(account,sid,c.body.ids("materialIds"),ref);
            if(orcid==null&&attachments.stream().noneMatch(m->m.s("materialType").equals("INSTITUTION_PROOF")))
                throw ApiError.of(40002,"Upload institutional proof or verify an ORCID iD.");
            if(p==null){p=d("portalId",id("P-"),"scholarId",sid,"bindingStatus","UNCLAIMED","accountId",null,"updatedAt",time());
                store.save("portals",p.s("portalId"),p);}
            String id=old==null?Json.id("C"):ref;
            D claim=(old==null?d():old).with("claimId",id,"scholarId",sid,"scholarName",s.s("name"),"portalId",p.s("portalId"),
                "accountId",account,"status","PENDING_REVIEW","kind",newProfile?"PROFILE_CREATION":"CLAIM","emailVerificationId",email.s("id"),
                "orcidVerificationId",orcid==null?null:orcid.s("id"),"maskedEmail",Records.mask(email.s("email")),"representativeAchievementIds",works,
                "materialIds",attachments.stream().map(x->x.s("materialId")).toList(),"statement",c.body.s("statement"),"version",old==null?1:old.n("version")+1,
                "submittedAt",time(),"updatedAt",time(),"reviewSyncStatus","NONE","createdEpoch",old==null?Auth.epoch():old.n("createdEpoch"),
                "appealCount",old==null?0:old.n("appealCount"));
            store.save("claims",id,claim);
            if(newProfile)store.save("scholars",sid,s.with("profileCreationClaimId",id));
            proof.consume(email,id);proof.consume(orcid,id);proof.attach(attachments,id);
            auth.audit(c,old==null?"CLAIM_CREATE":"CLAIM_RESUBMIT","CLAIM_APPLICATION",id,"SUCCESS");
            Records.notify(store,account,"CLAIM_SUBMITTED","Profile application submitted for review",id);
            return old==null?at(201,receipt(claim),"/api/v1/claims/"+id):ok(receipt(claim));
        });
    }
    private Wire.Result review(Wire.Call c){
        return store.tx(()->{
            D old=owned(c.p.s("claimId"),c,true);requireStatus(old,"PENDING_REVIEW");ApiError.version(old,c.body.n("expectedVersion"));
            if(old.s("accountId").equals(c.account()))throw ApiError.denied();
            String decision=c.body.s("decision"),comment=c.body.s("comment").strip();
            if(old.n("appealCount")>0&&Set.of("APPROVE","REJECT").contains(decision)&&old.s("originalRejectReviewerId").equals(c.account()))
                throw ApiError.denied();
            boolean approved=decision.equals("APPROVE"),rejected=decision.equals("REJECT");
            if(!approved&&comment.isBlank())throw ApiError.of(40002,"Add a reason when returning or rejecting the application.");
            if(approved){
                List<String> needed=creation(old)?List.of("EMAIL","IDENTITY"):List.of("EMAIL","IDENTITY","REPRESENTATIVE_WORKS");
                if(!c.body.ids("checkedItems").containsAll(needed))throw ApiError.of(40002,"Confirm the required identity checks.");
                D p=store.require("portals",old.s("portalId"));
                if(p.s("bindingStatus").equals("CLAIMED"))throw ApiError.conflict("The profile already has an approved owner.");
                D s=store.require("scholars",old.s("scholarId"));
                if(creation(old)){
                    if(Records.visible(s)||!old.s("claimId").equals(s.s("profileCreationClaimId"))||!old.s("accountId").equals(s.s(DRAFT_FLAG)))throw ApiError.conflict("The profile draft no longer matches the application.");
                    ensureDistinct(s,store.require("proof",old.s("emailVerificationId")).s("email"));
                }
                if(!old.s("orcidVerificationId").isBlank()){
                    String orcid=store.require("proof",old.s("orcidVerificationId")).s("orcid");
                    if(store.scholarsBy(orcid,true,false).stream().anyMatch(other->!other.s("scholarId").equals(s.s("scholarId"))))
                        throw ApiError.conflict("ORCID is already linked to another profile.");
                    store.save("scholars",s.s("scholarId"),s.with("orcid","https://orcid.org/"+orcid,"isPublic",true,"updatedAt",time()));
                }else if(creation(old))store.save("scholars",s.s("scholarId"),s.with("isPublic",true,"updatedAt",time()));
                store.save("portals",p.s("portalId"),p.with("bindingStatus","CLAIMED","accountId",old.s("accountId"),"updatedAt",time()));
            }
            String outcome=approved?"APPROVED":rejected?"REJECTED":"RETURNED",rid=id("R");
            D next=old.with("status",outcome,"reviewedAt",time(),"reviewComment",comment,"reviewSyncStatus","APPLIED","updatedAt",time(),"version",old.n("version")+1);
            if(rejected){
                long appealDays=7;
                try{appealDays=Math.max(1,Long.parseLong(Settings.get("ASAP_APPEAL_DEADLINE_DAYS","7")));}catch(NumberFormatException ignored){}
                next=next.with("appealUntil",old.n("appealCount")==0?Auth.epoch()+appealDays*86400:0,"coolingUntil",Auth.epoch()+30*86400,
                    "originalRejectReviewerId",old.s("originalRejectReviewerId",c.account()));
            }
            store.save("claims",old.s("claimId"),next);
            store.save("claimReviews",rid,d("claimId",old.s("claimId"),"reviewId",rid,"reviewerAccountId",c.account(),"decision",decision,
                "comment",comment,"checkedItems",c.body.ids("checkedItems"),"reviewedAt",time(),"sequence",next.n("version")));
            Records.notify(store,old.s("accountId"),"CLAIM_REVIEWED","Profile application "+outcome.toLowerCase(Locale.ROOT),old.s("claimId"));
            auth.audit(c,"CLAIM_REVIEW","CLAIM_APPLICATION",old.s("claimId"),decision);
            return ok(d("reviewId",rid,"claimId",old.s("claimId"),"decision",decision,"status",outcome,"reviewSyncStatus","APPLIED","version",next.n("version")));
        });
    }
    private Wire.Result presentation(Wire.Call c){
        String scholar=Records.scholarId(c.p.s("scholarId"));
        if(c.op.equals("getProfileWorkspace")){
            D portal=records.ownedPortal(c.account(),scholar);
            return ok(d("biography",portal.s("biography"),"version",portal.n("presentationVersion")));
        }
        if(c.op.equals("listProfileWorkspaceRecords")){
            var hidden=new HashSet<>(records.ownedPortal(c.account(),scholar).ids("hiddenAchievements"));
            return ok(Records.page(records.authored(scholar).stream()
                .sorted(Comparator.comparingLong(Records::year).reversed().thenComparing(row->row.s("achievementId")))
                .map(row->Records.summary(row).with("hiddenOnProfile",hidden.contains(row.s("achievementId")))).toList(),c.q));
        }
        return store.tx(()->{
            D portal=records.ownedPortal(c.account(),scholar);
            long version=portal.n("presentationVersion");
            if(c.body.n("expectedVersion")!=version)throw ApiError.of(40902,"The profile changed. Refresh it first.");
            String id=portal.s("portalId");
            D next,response;
            if(c.op.equals("updateProfileBiography")){
                String biography=clean(c.body.s("biography"),2000);
                if(biography.equals(portal.s("biography")))return ok(d("biography",biography,"version",version));
                next=portal.with("biography",biography);
                response=d("biography",biography);
            }else{
                String achievement=c.p.s("achievementId");
                if(!Records.hasAuthor(records.achievement(achievement),scholar))throw ApiError.denied();
                var hidden=new LinkedHashSet<>(portal.ids("hiddenAchievements"));
                boolean hide=c.body.b("hiddenOnProfile");
                response=d("achievementId",achievement,"hiddenOnProfile",hide);
                if(!(hide?hidden.add(achievement):hidden.remove(achievement)))return ok(response.with("version",version));
                next=portal.with("hiddenAchievements",new ArrayList<>(hidden));
            }
            store.save("portals",id,next.with("presentationVersion",version+1,"updatedAt",time()));
            auth.audit(c,c.op.equals("updateProfileBiography")?"PROFILE_BIOGRAPHY":"PROFILE_RECORD_VISIBILITY","PORTAL",id,"SUCCESS");
            return ok(response.with("version",version+1));
        });
    }
    Wire.Result run(Wire.Call c){
        return switch(c.op){
            case "listOwnedProfiles"->ok(d("list",store.all("portals").stream().filter(p->p.s("accountId").equals(c.account())&&p.s("bindingStatus").equals("CLAIMED"))
                .map(p->store.find("scholars",p.s("scholarId"))).filter(Records::visible).map(s->s.select("scholarId","name"))
                .sorted(Comparator.comparing((D s)->s.s("name")).thenComparing(s->s.s("scholarId"))).toList()));
            case "getProfileWorkspace","updateProfileBiography","listProfileWorkspaceRecords","updateProfileRecordVisibility"->presentation(c);
            case "getMyNewProfile"->ok(d("draft",draftView(myDraft(c.account()))));
            case "saveMyNewProfile"->ok(d("draft",saveDraft(c)));
            case "submitNewProfile"->submit(c,true,false);
            case "createClaim"->submit(c,false,false);
            case "resubmitClaim"->submit(c,false,true);
            case "getClaimResubmissionEvidence"->{
                D claim=owned(c.p.s("claimId"),c,false);requireStatus(claim,"RETURNED");
                D email=store.find("proof",claim.s("emailVerificationId"));
                D orcid=store.find("proof",claim.s("orcidVerificationId"));
                D scholar=proof.target(claim.s("scholarId"),c.account());
                boolean reusable=email!=null&&scholar.ids("verificationEmails").contains(email.s("email"));
                yield ok(d("email",reusable?email.s("email"):null,"emailVerificationId",reusable?email.s("id"):null,
                    "orcidVerificationId",orcid==null?null:orcid.s("id")));
            }
            case "getClaim"->ok(detail(owned(c.p.s("claimId"),c,true),c));
            case "getNewProfileForClaim"->{
                D r=owned(c.p.s("claimId"),c,true);
                D id=creation(r)?newProfileSummary(store.require("scholars",r.s("scholarId"))):null;
                yield ok(d("profile",id));
            }
            case "reviewClaim"->review(c);
            case "listMyClaims","listAdminClaims"->{
                boolean adminQueue=c.op.equals("listAdminClaims");
                var rows=store.all("claims").stream().filter(a->adminQueue||a.s("accountId").equals(c.account()));
                String status=c.q.s("status");
                if(adminQueue&&!Wire.parameters(c.req.query()).containsKey("status"))status=c.q.b("appealOnly")?"APPEALING":"PENDING_REVIEW";
                final String selected=status;
                yield ok(Records.page(rows.filter(a->selected.isBlank()||a.s("status").equals(selected))
                    .filter(a->!c.q.b("appealOnly")||a.n("appealCount")>0)
                    .filter(a->c.q.s("scholarId").isBlank()||a.s("scholarId").equals(Records.scholarId(c.q.s("scholarId"))))
                    .filter(a->includes(a.s("scholarName"),c.q.s("q"))).sorted(Comparator.comparing((D p)->p.s("submittedAt")).reversed())
                    .map(this::brief).toList(),c.q));
            }
            case "appealClaim"->store.tx(()->{
                D r=owned(c.p.s("claimId"),c,false);ApiError.version(r,c.body.n("expectedVersion"));if(!canAppeal(r,c))throw ApiError.conflict("This appeal is not available.");
                String id=id("AP");var attachments=proof.materials(c.account(),r.s("scholarId"),c.body.ids("materialIds"),r.s("claimId"));
                proof.attach(attachments,r.s("claimId"));
                store.save("appeals",r.s("claimId"),d("appealId",id,"claimId",r.s("claimId"),"reason",c.body.s("reason"),"status","SUBMITTED",
                    "materialIds",attachments.stream().map(a->a.s("materialId")).toList()));
                D next=r.with("version",r.n("version")+1,"status","APPEALING","appealCount",1,"reviewSyncStatus","NONE","updatedAt",time());
                store.save("claims",r.s("claimId"),next);auth.audit(c,"CLAIM_APPEAL","CLAIM_APPLICATION",r.s("claimId"),"SUCCESS");
                return at(201,next.select("claimId","status","version","appealCount").with("appealId",id),"/api/v1/claims/"+r.s("claimId"));
            });
            case "acceptClaimAppeal"->store.tx(()->{
                D r=owned(c.p.s("claimId"),c,true);ApiError.version(r,c.body.n("expectedVersion"));requireStatus(r,"APPEALING");
                D appeal=store.require("appeals",r.s("claimId"));store.save("appeals",r.s("claimId"),appeal.with("status","ACCEPTED"));
                D next=r.with("version",r.n("version")+1,"status","PENDING_REVIEW","updatedAt",time());store.save("claims",r.s("claimId"),next);
                String rid=id("R");
                store.save("claimReviews",rid,d("claimId",r.s("claimId"),"reviewId",rid,"reviewerAccountId",c.account(),"decision","APPEAL_ACCEPT",
                    "comment",c.body.s("comment"),"reviewedAt",time(),"sequence",next.n("version")));
                auth.audit(c,"CLAIM_APPEAL_ACCEPT","CLAIM_APPLICATION",r.s("claimId"),"SUCCESS");
                Records.notify(store,r.s("accountId"),"CLAIM_APPEAL_ACCEPTED","Appeal accepted for review",r.s("claimId"));return ok(detail(next,c));
            });
            case "listNotifications"->ok(Records.page(store.all("notifications").stream().filter(n->n.s("accountId").equals(c.account()))
                .filter(n->!c.q.containsKey("read")||n.b("read")==c.q.b("read")).sorted(Comparator.comparing((D a)->a.s("createdAt")).reversed()).toList(),c.q));
            case "markNotificationRead"->{
                D notice=store.require("notifications",c.p.s("id"));if(!notice.s("accountId").equals(c.account()))throw ApiError.missing();
                store.save("notifications",notice.s("notificationId"),notice.with("read",true));yield ok(d("notificationId",notice.s("notificationId"),"read",true));
            }
            default->throw ApiError.missing();
        };
    }
}
