package asap;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import static asap.Json.*;
import static asap.Settings.Role.*;
import static asap.Wire.*;

public final class Api implements AutoCloseable {
    final Settings settings;
    final Contract contract;
    final Store store;
    final ObjectsStore blobs;
    final Auth auth;
    final Records records;
    final Index index;
    final Evidence evidence;
    final Discovery discovery;
    final Portal portal;
    final Changes changes;
    final Harvest harvest;
    public final HarvestWorker worker;
    private static final Set<String> SCHOLAR_ONLY=Set.of("createClaim","resubmitClaim","appealClaim","listMyClaims","uploadClaimMaterial",
        "createEmailVerification","verifyClaimEmail","createOrcidAuthorization","verifyClaimOrcid","createChangeApplication","resubmitChangeApplication",
        "getMyNewProfile","saveMyNewProfile","submitNewProfile","getProfileWorkspace","updateProfileBiography",
        "listProfileWorkspaceRecords","updateProfileRecordVisibility","listMyChangeApplications","listOwnedProfiles","getClaimResubmissionEvidence");
    private static final Set<String> EVIDENCE=Set.of("uploadClaimMaterial","getClaimMaterialAccess","createEmailVerification","verifyClaimEmail",
        "createOrcidAuthorization","verifyClaimOrcid");
    private static final Set<String> AUTH=Set.of("login","logout","refreshToken","registerResearcher","getCurrentAccount");
    private static final Set<String> CHANGES=Set.of("createChangeApplication","resubmitChangeApplication","getChangeApplication","listAdminChangeApplications",
        "reviewChangeApplication","listAuditLogs","listMyChangeApplications");
    private static final Set<String> DISCOVERY=Set.of("listScholars","getScholarPortal","listScholarAchievements","listFields","listInstitutions");
    private static final Map<String,String> FIXTURES=Map.of("/demo/fixtures/hu-ning-institution-proof.png","hu-ning-institution-proof.png",
        "/demo/fixtures/new-profile-institution-proof.png","new-profile-institution-proof.png");
    private static final Map<String,String> SECURITY=Map.of("X-Content-Type-Options","nosniff","Referrer-Policy","no-referrer","Cache-Control","no-store");
    private static final String CSP="default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; object-src 'none'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'; img-src 'self' data:";
    public Api(Settings settings,ObjectsStore objects,Auth.Passwords passwords,Evidence.Mail mail){
        this(settings,objects,passwords,mail,null);
    }
    public Api(Settings settings,ObjectsStore objects,Auth.Passwords passwords,Evidence.Mail mail,javax.sql.DataSource source){
        this.settings=settings;contract=new Contract(settings.contract());
        store=source==null?Store.open(settings):new Store.Sql(settings,true,source);
        blobs=objects;auth=new Auth(store,settings,passwords);
        records=new Records(store,settings);
        if(settings.role()==ONLINE){auth.seed();records.seed();records.initializeClassification();}
        else if(settings.role()==DATA_EXECUTOR)ReferenceData.install(store);
        index=Index.open(settings,store);
        if(settings.role()==DATA_EXECUTOR&&index instanceof Index.Css css&&Settings.on("ASAP_CSS_INITIALIZE",false))css.initialize();
        evidence=new Evidence(store,records,blobs,auth,settings,mail);
        discovery=new Discovery(store,records,index);portal=new Portal(store,records,evidence,auth);changes=new Changes(store,records,evidence,auth);
        harvest=new Harvest(store,blobs,auth,settings);worker=new HarvestWorker(harvest,records,index,changes);
    }
    public void refreshStatistics(){
        try{discovery.analytics.warm();}
        catch(RuntimeException e){System.err.println("Statistics refresh failed: "+e.getClass().getSimpleName());}
    }
    public void runScheduledHarvest(){
        try{harvest.triggerScheduledIncremental();}
        catch(RuntimeException e){System.err.println("Scheduled harvest check failed: "+e.getClass().getSimpleName());}
    }
    public void runDailyMaintenance(){
        try{
            long retentionDays=180;
            try{retentionDays=Math.max(1,Long.parseLong(Settings.get("ASAP_MATERIAL_RETENTION_DAYS","180").strip()));}
            catch(NumberFormatException ignored){}
            evidence.cleanupExpiredMaterials(Auth.epoch(),retentionDays);
            String yesterday=java.time.LocalDate.now(java.time.ZoneOffset.UTC).minusDays(1).toString();
            if(store.find("auditDigests",yesterday)==null)auth.exportDailyAuditDigest(yesterday,blobs);
        }catch(RuntimeException e){System.err.println("Daily maintenance failed: "+e.getClass().getSimpleName());}
    }
    private Response special(Request req){
        String k=req.path();
        if(k.equals("/healthz"))return Response.json(200,d("status","UP","role",settings.role().name(),"runtime","JAVA17"));
        if(k.equals("/openapi.json"))return Response.json(200,contract.document.with("servers",List.of(d("url",settings.baseUrl()))));
        if(settings.role()!=ONLINE)throw ApiError.missing();
        if(k.equals("/demo/config.json")){
            boolean demo=!settings.cloud();
            return Response.json(200,d("orcidMode",evidence.realOrcid()?"ORCID":"LOCAL","orcidRedirect",evidence.callback(),
                "demoMailbox",demo?settings.data().resolve("mail").normalize().toString().replace('\\','/'):null,
                "demoClaimSample",demo?d("scholarId",Records.HU,"email","hu@university.example","evidenceUrl","/demo/fixtures/hu-ning-institution-proof.png"):null,
                "demoNewProfileSample",demo?d("name","Jordan Example","email","jordan.profile@example.test","evidenceUrl","/demo/fixtures/new-profile-institution-proof.png"):null));
        }
        if(k.equals("/demo/orcid-consent"))return evidence.localConsent(req.query());
        if(k.startsWith("/demo/materials/"))return evidence.download(k.substring("/demo/materials/".length()));
        if(FIXTURES.containsKey(k)&&!settings.cloud()){
            String name=FIXTURES.get(k);
            try{
                byte[] b;
                Path path=settings.contract().toAbsolutePath().getParent().resolve("../samples").resolve(name).normalize();
                if(Files.exists(path))b=Files.readAllBytes(path);
                else try(var stream=Api.class.getResourceAsStream("/samples/"+name)){
                    if(stream==null)throw ApiError.missing();b=stream.readAllBytes();}
                return Response.raw(200,"image/png",b).add(Map.of("Content-Disposition","attachment; filename=\""+name+"\""));
            }catch(IOException e){throw ApiError.missing();}
        }
        throw ApiError.missing();
    }
    private Result dispatch(Call c){
        if(AUTH.contains(c.op))return auth.run(c);
        if(EVIDENCE.contains(c.op))return evidence.run(c);
        if(CHANGES.contains(c.op))return changes.run(c);
        if(settings.role()==CRAWL_CONTROL)return harvest.run(c);
        if(settings.role()==SEARCH||DISCOVERY.contains(c.op)||c.op.startsWith("getStats")||Set.of("getFieldStats","getInstitutionStats","getHotTopics","getCoauthorNetwork").contains(c.op))return discovery.run(c);
        return portal.run(c);
    }
    private Result idempotent(Call c){
        String key=c.req.h("Idempotency-Key");
        if(!key.matches("[!-~]{16,128}"))throw ApiError.field("Idempotency-Key","Use 16–128 visible characters.");
        String slot=sha(c.account()+"|"+c.req.method()+"|"+c.req.path()+"|"+key),sig=signature(c.body);
        return store.tx(AUTH.contains(c.op)?Store.Scope.IDENTITY:Store.Scope.CATALOG,()->{
            D previous=store.find("idempotency",slot);
            if(previous!=null&&previous.n("expires")>Auth.epoch()){
                if(!previous.s("signature").equals(sig))throw ApiError.of(40903,"This idempotency key was used with a different request.");
                var headers=new LinkedHashMap<String,String>();previous.o("headers").forEach((k,v)->headers.put(k,String.valueOf(v)));
                return new Result((int)previous.n("status"),previous.get("value"),headers,null);
            }
            Result response=dispatch(c);
            store.save("idempotency",slot,d("signature",sig,"status",response.status(),"value",response.value(),"headers",response.headers(),"expires",Auth.epoch()+86400));
            return response;
        });
    }
    public Response handle(Request req){
        String supplied=req.h("X-Trace-Id");String trace=supplied.matches("[A-Za-z0-9_-]{1,64}")?supplied:id("tr_");
        Map<String,String> headers=new LinkedHashMap<>(SECURITY);headers.put("X-Trace-Id",trace);headers.put("Content-Security-Policy",CSP);
        try{
            if(!req.path().startsWith("/api/v1/")){
                if(!Set.of("GET","HEAD").contains(req.method()))throw ApiError.missing();return special(req).add(headers);
            }
            var match=contract.match(req.method(),req.path());var r=match.route();
            if(settings.role()!=r.owner())throw ApiError.missing();
            if(!Set.of("GET","HEAD").contains(req.method())&&!req.h("Origin").isEmpty()&&!req.h("Origin").equals(settings.baseUrl()))throw ApiError.denied();
            Auth.Actor actor=null;
            if(r.bearer())actor=req.h("Authorization").isEmpty()&&r.optional()?null:auth.identify(req.h("Authorization"));
            if(req.path().startsWith("/api/v1/admin/")||r.op().equals("getTask")){
                if(actor==null)throw ApiError.unauthorized();if(!actor.role().equals("ADMIN"))throw ApiError.denied();
            }
            if(SCHOLAR_ONLY.contains(r.op())&&(actor==null||!actor.role().equals("SCHOLAR")))throw ApiError.denied();
            Map<String,Part> form=req.h("Content-Type").toLowerCase(Locale.ROOT).startsWith("multipart/form-data")?multipart(req):Map.of();
            D body=contract.request(r,req,form);
            if(Set.of("createClaim","resubmitClaim").contains(r.op())&&body.containsKey("applicantAccountId"))throw ApiError.denied();
            Call c=new Call(req,r.op(),trace,match.p(),contract.query(r,parameters(req.query())),body,form,actor);
            Result result=r.idem()?idempotent(c):dispatch(c);headers.putAll(result.headers());
            if(result.raw()!=null)return result.raw().add(headers);
            if(result.status()==204)return new Response(204,headers,new byte[0]);
            return Response.json(result.status(),d("code",0,"msg","success","data",result.value(),"traceId",trace)).add(headers);
        }catch(ApiError ex){
            if(ex.status()==401)headers.put("WWW-Authenticate","Bearer");
            headers.putAll(ex.headers);
            D payload=d("code",ex.code,"msg",ex.getMessage(),"data",null,"traceId",trace);
            if(!ex.fields.isEmpty())payload.put("errors",ex.fields);
            return Response.json(ex.status(),payload).add(headers);
        }catch(RuntimeException ex){
            System.err.println("Request failed "+trace+": "+ex.getClass().getSimpleName());
            return Response.json(500,d("code",50001,"msg","The service could not handle this request.","data",null,"traceId",trace)).add(headers);
        }
    }
    // Only the crawl-control process invokes this from its internal CCE dispatcher.
    public List<D> workerJobs(){
        if(settings.role()!=CRAWL_CONTROL)throw new IllegalStateException("Only crawl control may dispatch execution units");
        return store.all("tasks").stream().filter(Harvest::active).map(t->d("taskId",t.s("taskId"),"attempt",t.n("executionAttempt"),
            "worker",Set.of("GOVERNING","INDEXING").contains(t.s("phase"))?"data-executor":"crawl-executor")).toList();
    }
    @Override public void close(){blobs.close();}
}
