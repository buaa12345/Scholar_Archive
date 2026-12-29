package asap;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.time.Duration;
import java.security.SecureRandom;
import java.util.*;
import static asap.Json.*;
import static asap.Wire.Result.*;

public final class Evidence {
    public interface Mail { void send(String id,String address,String code); }
    final Store store;
    private final Records records;
    private final ObjectsStore objects;
    private final Auth auth;
    private final Settings settings;
    private final Mail mail;
    interface Exchange { D post(URI uri,String form); }
    private final Exchange exchange;
    private final String orcidClient,orcidSecret,orcidHost,redirectUri;
    private final SecureRandom random=new SecureRandom();
    public Evidence(Store store,Records records,ObjectsStore objects,Auth auth,Settings settings,Mail configured){
        this(store,records,objects,auth,settings,configured,Settings.get("ASAP_ORCID_CLIENT_ID",""),
            Settings.get("ASAP_ORCID_CLIENT_SECRET",""),Settings.on("ASAP_ORCID_SANDBOX",false),
            Settings.get("ASAP_ORCID_REDIRECT",settings.baseUrl()+"/auth/orcid/callback"),Evidence::postToken);
    }
    Evidence(Store store,Records records,ObjectsStore objects,Auth auth,Settings settings,Mail configured,
             String client,String secret,boolean sandbox,String redirect,Exchange exchange){
        this.store=store;this.records=records;this.objects=objects;this.auth=auth;this.settings=settings;
        orcidClient=client;orcidSecret=secret;redirectUri=redirect;this.exchange=exchange;
        orcidHost=sandbox?"https://sandbox.orcid.org":"https://orcid.org";
        if(client.isBlank()!=secret.isBlank())throw new IllegalStateException("Set both ORCID client credentials or neither");
        if(realOrcid()&&(!redirect.equals(settings.baseUrl()+"/auth/orcid/callback")||
            https(redirect)==null&&(!sandbox||settings.cloud()||!Set.of("127.0.0.1","localhost").contains(URI.create(redirect).getHost()))))
            throw new IllegalStateException("ORCID callback must use the configured portal origin and HTTPS");
        mail=configured!=null?configured:settings.cloud()?(id,to,code)->{throw ApiError.unavailable();}:
            (id,to,code)->{try{Path folder=settings.data().resolve("mail");Files.createDirectories(folder);
                Files.writeString(folder.resolve(id+".txt"),"To: "+to+"\nSubject: Scholar Archive demo\n\n"+code+"\n",StandardOpenOption.CREATE_NEW);
            }catch(IOException e){throw ApiError.unavailable();}};
    }
    boolean realOrcid(){return !orcidClient.isBlank()&&!orcidSecret.isBlank();}
    String callback(){return redirectUri;}
    D target(String sid,String account){
        D s=store.find("scholars",Records.scholarId(sid));
        if(s!=null&&!Records.visible(s)&&s.s("createdProfileAccountId").equals(account))return s;
        return records.scholar(sid);
    }
    static String canonicalOrcid(String value){
        String v=(value==null?"":value.strip()).replaceFirst("^https://orcid\\.org/","").replace("-","").toUpperCase(Locale.ROOT);
        if(!v.matches("[0-9]{15}[0-9X]"))return "";
        int t=0;for(int i=0;i<15;i++)t=(t+(v.charAt(i)-'0'))*2;
        int digit=(12-t%11)%11;
        if(v.charAt(15)!=(digit==10?'X':(char)('0'+digit)))return "";
        return v.substring(0,4)+"-"+v.substring(4,8)+"-"+v.substring(8,12)+"-"+v.substring(12);
    }
    D proof(String account,String sid,String id,String type,String acceptedId){
        D p=store.find("proof",id);
        if(p==null||!p.s("accountId").equals(account)||!p.s("scholarId").equals(sid)||!p.s("type").equals(type)||
            (!p.s("consumedBy").isBlank()&&!p.s("consumedBy").equals(acceptedId))||
            (p.s("consumedBy").isBlank()&&p.n("expires")<=Auth.epoch()))throw ApiError.of(40002,"Verify the identity again; the proof is missing or expired.");
        return p;
    }
    D makeProof(String kind,String acct,String sid,String value){
        String id=id(kind.equals("EMAIL")?"EV":"OV");
        D p=d("id",id,"type",kind,"accountId",acct,"scholarId",sid,
            kind.equals("EMAIL")?"email":"orcid",value,"expires",Auth.epoch()+1800,"consumedBy",null);
        store.save("proof",id,p);return p;
    }
    void consume(D proof,String claim){if(proof!=null)store.save("proof",proof.s("id"),proof.with("consumedBy",claim));}
    List<D> materials(String account,String sid,List<String> ids,String allowLink){
        if(ids.size()>5)throw ApiError.of(40002,"At most five attachments are allowed.");
        var out=new ArrayList<D>();
        for(String id:ids){
            D m=store.require("material",id);
            if(!m.s("accountId").equals(account)||!m.s("scholarId").equals(sid))throw ApiError.missing();
            if(!m.s("status").equals("AVAILABLE")||m.s("objectKey").isBlank())
                throw ApiError.of(40002,"An attachment has been purged or is no longer available.");
            try{objects.get(m.s("objectKey"));}
            catch(RuntimeException e){throw ApiError.of(40002,"An attachment file is missing or has been purged.");}
            if(!m.s("attachedTo").isBlank()&&!m.s("attachedTo").equals(allowLink))throw ApiError.conflict("An attachment is already used by another submission.");
            out.add(m);
        }
        return out;
    }
    void attach(List<D> materials,String request){for(D m:materials)store.save("material",m.s("materialId"),m.with("attachedTo",request));}
    List<D> publishedMaterials(List<String> ids){return ids.stream().map(k->store.find("material",k)).filter(Objects::nonNull)
        .map(m->m.select("materialId","fileName","mediaType","size","status","materialType","uploadedAt")).toList();}
    private void safeFile(Wire.Part f){
        byte[] b=f.body();if(b.length>10*1024*1024)throw ApiError.of(41301,"Attachment is too large.");
        String t=f.media();
        boolean valid=t.equals("application/pdf")&&b.length>=5&&new String(b,0,5,StandardCharsets.US_ASCII).equals("%PDF-")||
            t.equals("image/png")&&b.length>24&&b[0]==(byte)137&&b[1]==80&&b[2]==78&&b[3]==71&&b[12]==73&&b[13]==72&&b[14]==68&&b[15]==82||
            t.equals("image/jpeg")&&b.length>3&&b[0]==(byte)255&&b[1]==(byte)216&&b[b.length-2]==(byte)255&&b[b.length-1]==(byte)217;
        if(!valid)throw ApiError.of(41501,"Choose a PDF, JPEG or PNG with a valid file signature.");
    }
    private String orcidExchange(String code,String redirect){
        String form="client_id="+enc(orcidClient)+"&client_secret="+enc(orcidSecret)+"&grant_type=authorization_code&code="+enc(code)+"&redirect_uri="+enc(redirect);
        return canonicalOrcid(exchange.post(URI.create(orcidHost+"/oauth/token"),form).s("orcid"));
    }
    private static final HttpClient CLIENT=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(6))
        .followRedirects(HttpClient.Redirect.NEVER).build();
    private static D postToken(URI endpoint,String form){
        try{
            var reply=CLIENT.send(HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(8))
                .header("Accept","application/json").header("Content-Type","application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form)).build(),HttpResponse.BodyHandlers.ofByteArray());
            if(reply.statusCode()!=200||reply.body().length>65536)throw ApiError.of(40002,"ORCID did not confirm this authorization.");
            return Json.read(reply.body());
        }catch(IOException|InterruptedException ex){if(ex instanceof InterruptedException)Thread.currentThread().interrupt();throw ApiError.unavailable();}
    }
    private static String enc(String arg){return URLEncoder.encode(arg,StandardCharsets.UTF_8);}
    public Wire.Response localConsent(String query){
        if(settings.cloud()||realOrcid())throw ApiError.missing();
        var p=Wire.parameters(query);
        String key=p.getOrDefault("authorizationId",List.of("")).get(0),ticket=p.getOrDefault("ticket",List.of("")).get(0);
        if(!key.matches("OA[a-f0-9-]{36}")||!ticket.matches("[A-Za-z0-9_-]{20,100}"))throw ApiError.missing();
        D a=store.require("orcidAuth",key);
        if(a.n("expires")<=Auth.epoch()||!a.s("ticketHash").equals(sha(ticket))||a.b("used"))throw ApiError.missing();
        if(!p.containsKey("confirm")){
            String html="<!doctype html><html lang=\"en\"><meta charset=\"utf-8\"><title>Local ORCID simulator</title><body><h1>Local ORCID simulator</h1><p>Course demo only. No real ORCID account is contacted.</p>"+
                "<form action=\"/demo/orcid-consent\"><input type=\"hidden\" name=\"authorizationId\" value=\""+key+
                "\"><input type=\"hidden\" name=\"ticket\" value=\""+ticket+"\"><button name=\"confirm\" value=\"1\">Authorize local demo</button></form></body></html>";
            return Wire.Response.raw(200,"text/html; charset=utf-8",html.getBytes(StandardCharsets.UTF_8));
        }
        String code=Auth.secret(24);
        store.save("orcidAuth",key,a.with("codeHash",sha(code)));
        return new Wire.Response(303,Map.of("Location",a.s("redirect")+"?code="+enc(code)+"&state="+enc(a.s("state"))),new byte[0]);
    }
    Wire.Response download(String ticket){
        if(!ticket.matches("[A-Za-z0-9_-]{20,100}"))throw ApiError.missing();
        D granted=store.require("materialAccess",sha(ticket));if(granted.n("expires")<=Auth.epoch())throw ApiError.missing();
        D file=store.require("material",granted.s("materialId"));
        if(file.s("status").equals("PURGED")||file.s("objectKey").isBlank())throw ApiError.missing();
        return Wire.Response.raw(200,"application/octet-stream",objects.get(file.s("objectKey")))
            .add(Map.of("Content-Disposition","attachment; filename*=UTF-8''"+enc(file.s("fileName")).replace("+","%20"),"Cache-Control","no-store"));
    }
    /**
     * AC-S04 retention cleanup: purges private evidence binaries closed > retentionDays (default 180)
     * while preserving anonymized review outcomes and metadata.
     */
    public int cleanupExpiredMaterials(long nowEpoch,long retentionDays){
        long cutoffMs=(nowEpoch-Math.max(1,retentionDays)*86400L)*1000L;
        int purged=0;
        for(D pending:store.all("materialPurge"))deleteMaterial(pending.s("materialId"),pending.s("objectKey"));
        for(D m:store.all("material")){
            if(m.s("status").equals("PURGED"))continue;
            String mid=m.s("materialId");
            String keyToDelete=store.tx(()->{
                D current=store.find("material",mid);
                if(current==null||current.s("status").equals("PURGED"))return null;
                String attached=current.s("attachedTo");
                long closedMs;
                if(attached.isBlank()){
                    closedMs=Governance.sourceTime(d("updatedAt",current.s("uploadedAt")));
                }else{
                    D parent=store.find("claims",attached);
                    if(parent==null)parent=store.find("changes",attached);
                    if(parent==null)return null;
                    if(!Set.of("APPROVED","REJECTED","APPLIED").contains(parent.s("status")))return null;
                    closedMs=Governance.sourceTime(d("updatedAt",parent.s("reviewedAt",parent.s("updatedAt"))));
                }
                if(closedMs<=0||closedMs>cutoffMs)return null;
                String key=current.s("objectKey");
                if(!key.isBlank())store.save("materialPurge",mid,d("materialId",mid,"objectKey",key));
                store.save("material",mid,current.with("status","PURGED","objectKey",null,"purgedAt",time(nowEpoch*1000)));
                for(D tok:store.all("materialAccess"))if(tok.s("materialId").equals(mid))store.delete("materialAccess",tok.s("tokenHash",""));
                auth.auditSystem("MATERIAL_RETENTION_PURGE","CLAIM_MATERIAL",mid,"SUCCESS");
                return key;
            });
            if(keyToDelete!=null){
                if(!keyToDelete.isBlank())deleteMaterial(mid,keyToDelete);
                purged++;
            }
        }
        return purged;
    }
    // Revoke access in the transaction above. Retry idempotent object deletion after outages.
    private void deleteMaterial(String id,String key){
        if(key.startsWith("obs/materials/")&&objects instanceof ObjectsStore.Local)return;
        try{objects.delete(key);}
        catch(ApiError e){
            System.err.println("Material deletion deferred until the next maintenance cycle.");
            return;
        }
        store.delete("materialPurge",id);
    }
    Wire.Result run(Wire.Call c){
        return switch(c.op){
            case "uploadClaimMaterial"->{
                auth.rate("upload:"+c.account(),25,3600);
                String sid=Records.scholarId(c.textPart("scholarId")),type=c.textPart("materialType");
                target(sid,c.account());
                if(!type.matches("[A-Z_]{2,40}"))throw ApiError.field("materialType","Invalid material type.");
                var part=c.part("file");safeFile(part);
                String mid=id("M"),where=objects.materialKey(mid);
                objects.put(where,part.body(),part.media());
                D record=d("materialId",mid,"fileName",clean(part.fileName(),200),"size",part.body().length,"mediaType",part.media(),
                    "status","AVAILABLE","materialType",type,"uploadedAt",time(),"objectKey",where,"accountId",c.account(),"scholarId",sid);
                store.save("material",mid,record);
                yield at(201,record.select("materialId","fileName","size","mediaType","status"),"/api/v1/claim-materials/"+mid+"/access");
            }
            case "getClaimMaterialAccess"->{
                var file=store.require("material",c.p.s("materialId"));
                if(!c.account().equals(file.s("accountId"))&&!(c.admin()&&!file.s("attachedTo").isBlank()))throw ApiError.missing();
                if(file.s("status").equals("PURGED")||file.s("objectKey").isBlank())throw ApiError.missing();
                String token=Auth.secret(24),hash=sha(token);long expires=Auth.epoch()+180;
                store.save("materialAccess",hash,d("tokenHash",hash,"materialId",file.s("materialId"),"expires",expires));
                yield ok(d("url","/demo/materials/"+token,"expiresAt",time(expires*1000)));
            }
            case "createEmailVerification"->{
                String sid=Records.scholarId(c.body.s("scholarId")),address=lower(c.body.s("email"));
                D scholar=target(sid,c.account());
                if(!scholar.ids("verificationEmails").contains(address))throw ApiError.of(40002,"Use the registered institutional email for this profile.");
                auth.rate("email:"+c.account()+":"+sid,1,60);
                auth.rate("email-h:"+c.account(),10,3600);
                String id=id("V"),salt=Auth.secret(16),code=String.format(Locale.ROOT,"%06d",random.nextInt(1_000_000));
                long exp=Auth.epoch()+600;
                store.save("emailChallenge",id,d("id",id,"email",address,"scholarId",sid,"accountId",c.account(),"salt",salt,
                    "hash",sha(salt+code),"expires",exp,"attempts",0,"used",false));
                try{mail.send(id,address,code);}catch(RuntimeException e){store.delete("emailChallenge",id);throw e;}
                yield at(201,d("verificationId",id,"expiresAt",time(exp*1000),"resendAfterSeconds",60),"/api/v1/claim-email-verifications/"+id+"/verify");
            }
            case "verifyClaimEmail"->{
                final String key=c.p.s("verificationId");
                D p=store.tx(()->{
                    D v=store.require("emailChallenge",key);
                    if(!v.s("accountId").equals(c.account()))throw ApiError.missing();
                    if(v.n("attempts")>=5)throw ApiError.retry(42901,"Verification attempts exhausted.",Math.max(1,v.n("expires")-Auth.epoch()));
                    if(v.b("used")||v.n("expires")<=Auth.epoch())throw ApiError.of(40002,"The verification code has expired or was already used.");
                    if(!v.s("hash").equals(sha(v.s("salt")+c.body.s("code")))){
                        store.save("emailChallenge",key,v.with("attempts",v.n("attempts")+1));return null;
                    }
                    store.save("emailChallenge",key,v.with("used",true));
                    return makeProof("EMAIL",c.account(),v.s("scholarId"),v.s("email"));
                });
                if(p==null)throw ApiError.of(40002,"The verification code is incorrect.");
                yield ok(d("emailVerificationId",p.s("id"),"verified",true,"expiresAt",time(p.n("expires")*1000)));
            }
            case "createOrcidAuthorization"->{
                String sid=Records.scholarId(c.body.s("scholarId")),redirect=c.body.s("redirectUri");
                D s=target(sid,c.account());
                if(!redirect.equals(callback()))throw ApiError.field("redirectUri","This redirect is not approved.");
                if(settings.cloud()&&!realOrcid())throw ApiError.unavailable();
                boolean local=!realOrcid();
                if(local&&(canonicalOrcid(s.s("orcid")).isBlank()||!s.ids("verificationEmails").contains(c.actor.data().s("email"))))
                    throw ApiError.of(40002,"No local ORCID identity is available; upload institutional proof instead.");
                String id=id("OA"),state=Auth.secret(24),ticket=Auth.secret(24);long expires=Auth.epoch()+600;
                store.save("orcidAuth",id,d("account",c.account(),"family",c.actor.family(),"scholarId",sid,"state",state,"redirect",redirect,
                    "provider",local?"local":orcidHost,"clientId",orcidClient,
                    "expires",expires,"ticketHash",sha(ticket),"used",false));
                String provider=local?settings.baseUrl()+"/demo/orcid-consent?authorizationId="+id+"&ticket="+enc(ticket):
                    orcidHost+"/oauth/authorize?client_id="+enc(orcidClient)+"&response_type=code&scope=%2Fauthenticate&redirect_uri="+enc(redirect)+"&state="+enc(state);
                yield at(201,d("authorizationId",id,"authorizationUrl",provider,"expiresAt",time(expires*1000)),"/api/v1/claim-orcid-verifications");
            }
            case "verifyClaimOrcid"->{
                String id=c.body.s("authorizationId"),sid=Records.scholarId(c.body.s("scholarId")),code=c.body.s("authorizationCode");
                D s=target(sid,c.account());
                store.tx(()->{
                    D a=store.require("orcidAuth",id);
                    if(!a.s("provider").equals(realOrcid()?orcidHost:"local")||!a.s("clientId").equals(orcidClient)||
                        !a.s("redirect").equals(callback())||settings.cloud()&&!realOrcid()||
                        !a.s("account").equals(c.account())||!a.s("family").equals(c.actor.family())||!a.s("scholarId").equals(sid)||
                        !a.s("state").equals(c.body.s("state"))||!a.s("redirect").equals(c.body.s("redirectUri"))||
                        a.n("expires")<=Auth.epoch()||a.b("used")||!realOrcid()&&!a.s("codeHash").equals(sha(code)))
                        throw ApiError.of(40002,"ORCID authorization does not match this session.");
                    store.save("orcidAuth",id,a.with("used",true));return null;
                });
                String value=realOrcid()?orcidExchange(code,c.body.s("redirectUri")):canonicalOrcid(s.s("orcid"));
                if(value.isBlank()||!canonicalOrcid(s.s("orcid")).isBlank()&&!canonicalOrcid(s.s("orcid")).equals(value))
                    throw ApiError.of(40002,"ORCID does not match the selected profile.");
                if(store.scholarsBy(value,true,false).stream().anyMatch(a->!a.s("scholarId").equals(sid)))
                    throw ApiError.conflict("ORCID is linked to another profile.");
                D proof=makeProof("ORCID",c.account(),sid,value);
                yield at(201,d("orcidVerificationId",proof.s("id"),"verified",true,"orcid",value,"expiresAt",time(proof.n("expires")*1000)),
                    "/api/v1/claim-orcid-verifications");
            }
            default->throw ApiError.missing();
        };
    }
}
