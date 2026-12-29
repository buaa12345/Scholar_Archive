package asap;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.security.spec.*;
import java.util.*;
import static asap.Json.*;
import static asap.Wire.Result.*;

public final class Auth {
    public record Actor(String id,String role,String jti,String family,D data){}
    public interface Passwords{String hash(String raw);boolean verifies(String raw,String encoded);}
    private static final SecureRandom RANDOM=new SecureRandom();
    static final long ACCESS=7200, REFRESH=604800;
    final Store store;
    private final Settings settings;
    private final Passwords passwords;
    private volatile PublicKey publicKey;
    private volatile PrivateKey privateKey;
    private static final String JWT_HEADER=base(Json.bytes(d("alg","RS256","typ","JWT")));
    public static final Passwords PORTABLE=new Passwords(){
        @Override public String hash(String raw){byte[] salt=new byte[18];RANDOM.nextBytes(salt);return "pbkdf2$"+base(salt)+"$"+base(derive(raw,salt));}
        @Override public boolean verifies(String raw,String encoded){
            if(encoded==null||!encoded.startsWith("pbkdf2$"))return false;
            String[] s=encoded.split("\\$");
            try{return s.length==3&&MessageDigest.isEqual(derive(raw,decode(s[1])),decode(s[2]));}catch(Exception e){return false;}
        }
    };
    private static byte[] derive(String raw,byte[] salt){
        try{return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(new PBEKeySpec(raw.toCharArray(),salt,120000,256)).getEncoded();}
        catch(GeneralSecurityException e){throw new IllegalStateException(e);}
    }

    public Auth(Store store,Settings settings,Passwords passwords){this.store=store;this.settings=settings;this.passwords=passwords;}
    static long epoch(){return System.currentTimeMillis()/1000;}
    static String base(byte[] b){return Base64.getUrlEncoder().withoutPadding().encodeToString(b);}
    static byte[] decode(String s){return Base64.getUrlDecoder().decode(s);}
    public static String secret(int n){byte[] bytes=new byte[n];RANDOM.nextBytes(bytes);return base(bytes);}
    private static byte[] pem(String f)throws java.io.IOException{return Base64.getDecoder().decode(Files.readString(Path.of(f)).replaceAll("-----[^-]+-----|\\s",""));}
    private synchronized void keys(boolean signing){
        if(publicKey!=null&&(!signing||privateKey!=null))return;
        try{
            KeyFactory factory=KeyFactory.getInstance("RSA");
            if(!settings.verifyKey().isBlank()){
                publicKey=factory.generatePublic(new X509EncodedKeySpec(pem(settings.verifyKey())));
                if(signing)privateKey=factory.generatePrivate(new PKCS8EncodedKeySpec(pem(settings.signingKey())));
                return;
            }
            if(settings.cloud())throw new IllegalStateException("JWT keys required");
            D saved=store.tx(Store.Scope.IDENTITY,()->{
                D doc=store.find("meta","jwt-local");if(doc!=null)return doc;
                try{KeyPairGenerator gen=KeyPairGenerator.getInstance("RSA");gen.initialize(2048);KeyPair kp=gen.generateKeyPair();
                    D pair=d("private",base(kp.getPrivate().getEncoded()),"public",base(kp.getPublic().getEncoded()));
                    store.save("meta","jwt-local",pair);return pair;
                }catch(GeneralSecurityException e){throw new IllegalStateException(e);}
            });
            publicKey=factory.generatePublic(new X509EncodedKeySpec(decode(saved.s("public"))));
            if(signing)privateKey=factory.generatePrivate(new PKCS8EncodedKeySpec(decode(saved.s("private"))));
        }catch(Exception e){throw new IllegalStateException("Cannot load JWT signing configuration",e);}
    }
    Actor identify(String auth){
        if(!auth.startsWith("Bearer ")||auth.length()>4096)throw ApiError.unauthorized();
        try{
            keys(false);
            String[] t=auth.substring(7).split("\\.");
            if(t.length!=3||!JWT_HEADER.equals(t[0]))throw ApiError.unauthorized();
            Signature check=Signature.getInstance("SHA256withRSA");check.initVerify(publicKey);check.update((t[0]+"."+t[1]).getBytes(StandardCharsets.US_ASCII));
            if(!check.verify(decode(t[2])))throw ApiError.unauthorized();
            D jwt=Json.read(decode(t[1]));
            if(jwt.n("exp")<=epoch()||!jwt.s("aud").equals("asap-api")||!jwt.s("iss").equals("asap-auth")
                ||store.find("revoked",jwt.s("jti"))!=null)throw ApiError.unauthorized();
            D person=store.find("accounts",jwt.s("sub"));
            if(person==null||!person.b("enabled")||!person.s("role").equals(jwt.s("role")))throw ApiError.unauthorized();
            return new Actor(person.s("accountId"),person.s("role"),jwt.s("jti"),jwt.s("sid"),person);
        }catch(Exception e){if(e instanceof ApiError a&&a.status()>=500)throw a;throw ApiError.unauthorized();}
    }
    private D tokens(D a,String family){
        keys(true);
        long now=epoch(),exp=now+ACCESS;
        String jti=id("J"),refresh=secret(36);
        String part=JWT_HEADER+"."+base(Json.bytes(d("sub",a.s("accountId"),"role",a.s("role"),"jti",jti,"sid",family,"iss","asap-auth",
            "aud","asap-api","iat",now,"exp",exp)));
        try{
            Signature sign=Signature.getInstance("SHA256withRSA");sign.initSign(privateKey);sign.update(part.getBytes(StandardCharsets.US_ASCII));
            String tok=part+"."+base(sign.sign());
            store.save("refresh",sha(refresh),d("key",sha(refresh),"accountId",a.s("accountId"),"family",family,"jti",jti,"accessExp",exp,"expires",now+REFRESH,"state","ACTIVE"));
            return d("accessToken",tok,"refreshToken",refresh,"expiresIn",ACCESS);
        }catch(GeneralSecurityException e){throw ApiError.unavailable();}
    }
    void rate(String name,long ceiling,long seconds){
        long now=epoch();
        store.tx(Store.Scope.QUOTA,()->{D r=store.find("quota",name);if(r==null||r.n("until")<=now)r=d("until",now+seconds,"count",0);
            if(r.n("count")>=ceiling)throw ApiError.retry(42901,"Too many requests.",r.n("until")-now);
            store.save("quota",name,r.with("count",r.n("count")+1));return null;});
    }
    private D account(String login){return store.all("accounts").stream().filter(x->login.equals(x.s("username"))||login.equals(x.s("email","@none"))).findFirst().orElse(null);}
    public void seed(){
        store.tx(Store.Scope.IDENTITY,()->{
            if(settings.seed()){
                if(store.find("meta","accounts-seeded")!=null)return null;
                addAccount("acct-r1","researcher","ScholarDemo!24","SCHOLAR","lin@university.example","Lin Wei");
                addAccount("acct-r2","researcher2","ScholarTwo!24","SCHOLAR","chen@university.example","Chen Ming");
                addAccount("acct-a1","admin","AdminDemo!24","ADMIN",null,"Demo Administrator");
                addAccount("acct-a2","reviewer","ReviewDemo!24","ADMIN",null,"Demo Reviewer");
                store.save("meta","accounts-seeded",d("at",time()));
            }else bootstrap(Settings.get("ASAP_BOOTSTRAP_ADMIN",""),Settings.get("ASAP_BOOTSTRAP_PASSWORD",""),
                Settings.get("ASAP_BOOTSTRAP_REVIEWER",""),Settings.get("ASAP_BOOTSTRAP_REVIEWER_PASSWORD",""));
            return null;
        });
    }

    void bootstrap(String first,String password,String second,String reviewerPassword){
        store.tx(Store.Scope.IDENTITY,()->{
            String admin=lower(first),reviewer=lower(second);
            boolean primary=!admin.isBlank()||!password.isBlank();
            boolean secondary=!reviewer.isBlank()||!reviewerPassword.isBlank();
            if(!primary&&!secondary)return null;
            if(primary)checkBootstrap(admin,password);
            if(secondary)checkBootstrap(reviewer,reviewerPassword);
            if(secondary&&primary&&(admin.equals(reviewer)||password.equals(reviewerPassword)))
                throw new IllegalStateException("Reviewers require different usernames and passwords");
            if(store.find("meta","accounts-seeded")==null){
                if(!primary)throw new IllegalStateException("Provision the primary administrator first");
                if(account(admin)!=null)throw new IllegalStateException("Bootstrap username already exists");
                addAccount(id("acct-"),admin,password,"ADMIN",null,"Administrator");
                store.save("meta","accounts-seeded",d("at",time()));
            }
            if(secondary&&store.find("meta","reviewer-seeded")==null){
                if(account(reviewer)!=null)throw new IllegalStateException("Reviewer username already exists");
                var admins=store.all("accounts").stream().filter(a->a.s("role").equals("ADMIN")&&a.b("enabled")).toList();
                if(admins.isEmpty()||admins.stream().anyMatch(a->passwords.verifies(reviewerPassword,a.s("passwordHash"))))
                    throw new IllegalStateException("A separate active administrator and independent password are required");
                D created=addAccount(id("acct-"),reviewer,reviewerPassword,"ADMIN",null,"Appeal reviewer");
                store.save("meta","reviewer-seeded",d("at",time(),"accountId",created.s("accountId")));
            }
            return null;
        });
    }
    private static void checkBootstrap(String name,String secret){
        if(!name.matches("[a-z0-9][a-z0-9_.-]{2,31}")||secret.strip().length()<14)
            throw new IllegalStateException("Invalid bootstrap account configuration");
    }
    private D addAccount(String id,String username,String raw,String role,String email,String name){
        D account=d("accountId",id,"username",username,"role",role,"email",email,"realName",name,"enabled",true,
            "passwordHash",passwords.hash(raw),"createdAt",time());
        store.save("accounts",id,account);return account;
    }
    public void audit(Wire.Call c,String action,String type,String subject,String result){
        String key=id("AU"),actorId=c.actor==null?null:c.actor.id,actorRole=c.actor==null?"SYSTEM":c.actor.role;
        store.save("audit",key,d("logId",key,"actorAccountId",actorId,"actorRole",actorRole,"operatorId",actorId,"operatorRole",actorRole,
            "action",action,"targetType",type,"targetId",subject,"result",result,"traceId",c.trace,"createdAt",time()));
    }
    public void auditSystem(String action,String type,String subject,String result){
        String key=id("AU");
        store.save("audit",key,d("logId",key,"actorAccountId",null,"actorRole","SYSTEM","operatorId",null,"operatorRole","SYSTEM",
            "action",action,"targetType",type,"targetId",subject,"result",result,"traceId",id("sys_"),"createdAt",time()));
    }
    /**
     * AC-S05 daily SHA-256 audit log digest export for tamper-evident verification.
     */
    public D exportDailyAuditDigest(String dateYmd,ObjectsStore objects){
        List<D> rows=store.all("audit").stream()
            .filter(r->r.s("createdAt").startsWith(dateYmd))
            .sorted(Comparator.comparing((D r)->r.s("createdAt")).thenComparing(r->r.s("logId")))
            .toList();
        String hash=signature(rows);
        String objectKey="audit-digests/"+dateYmd;
        D manifest=d("date",dateYmd,"count",rows.size(),"sha256",hash,
            "firstLogId",rows.isEmpty()?null:rows.get(0).s("logId"),
            "lastLogId",rows.isEmpty()?null:rows.get(rows.size()-1).s("logId"),
            "objectKey",objectKey,"generatedAt",time());
        if(objects!=null)objects.put(objectKey,Json.bytes(manifest),"application/json");
        store.save("auditDigests",dateYmd,manifest);
        return manifest;
    }
    public boolean verifyDailyAuditDigest(String dateYmd,ObjectsStore objects){
        D saved=store.find("auditDigests",dateYmd);
        if(saved==null)return false;
        List<D> rows=store.all("audit").stream()
            .filter(r->r.s("createdAt").startsWith(dateYmd))
            .sorted(Comparator.comparing((D r)->r.s("createdAt")).thenComparing(r->r.s("logId")))
            .toList();
        String actualHash=signature(rows);
        if(rows.size()!=saved.n("count")||!actualHash.equals(saved.s("sha256")))return false;
        if(objects!=null&&!saved.s("objectKey").isBlank()){
            try{
                D stored=Json.read(objects.get(saved.s("objectKey")));
                if(!actualHash.equals(stored.s("sha256"))||rows.size()!=stored.n("count"))return false;
            }catch(RuntimeException e){return false;}
        }
        return true;
    }
    private void revoke(String family){
        for(D r:store.all("refresh"))if(r.s("family").equals(family)){
            store.save("refresh",r.s("key"),r.with("state","REVOKED"));
            if(r.n("accessExp")>epoch())store.save("revoked",r.s("jti"),d("expires",r.n("accessExp")));
        }
    }
    public Wire.Result run(Wire.Call c){
        return switch(c.op){
            case "registerResearcher"->{
                rate("registration:"+c.req.remote(),12,900);
                String username=lower(c.body.s("username")),email=lower(c.body.s("email")),name=clean(c.body.s("realName"),80);
                if(name.isBlank())throw ApiError.field("realName","Enter a name.");
                D a=store.tx(Store.Scope.IDENTITY,()->{
                    if(account(username)!=null||!email.isBlank()&&account(email)!=null)throw ApiError.conflict("Choose a different username or email.");
                    return addAccount(id("acct-"),username,c.body.s("password"),"SCHOLAR",email.isBlank()?null:email,name);
                });
                yield at(201,d("accountId",a.s("accountId"),"username",username,"roles",List.of("SCHOLAR")),"/api/v1/auth/me");
            }
            case "login"->{
                String who=lower(c.body.s("username"));
                rate("login:"+c.req.remote()+":"+sha(who),12,60);
                D user=account(who);
                String raw=c.body.s("password");
                if(user==null){derive(raw,new byte[18]);throw ApiError.unauthorized();}
                String encoded=user.s("passwordHash");
                boolean legacy=encoded.startsWith("scrypt$");
                if(!user.b("enabled")||!(legacy?LegacyPassword.verifies(raw,encoded):passwords.verifies(raw,encoded)))
                    throw ApiError.unauthorized();
                String upgraded=legacy?passwords.hash(raw):encoded;
                D response=store.tx(Store.Scope.IDENTITY,()->{
                    D current=store.find("accounts",user.s("accountId"));
                    if(current==null||!current.b("enabled")||!current.s("passwordHash").equals(encoded))throw ApiError.unauthorized();
                    if(legacy){
                        current=current.with("passwordHash",upgraded);
                        store.save("accounts",current.s("accountId"),current);
                    }
                    return tokens(current,id("F")).with("refreshExpiresIn",REFRESH,"roles",List.of(current.s("role")));
                });
                yield ok(response);
            }
            case "refreshToken"->{
                rate("refresh:"+c.req.remote(),45,60);
                String hash=sha(c.body.s("refreshToken"));
                D result=store.tx(Store.Scope.IDENTITY,()->{
                    D old=store.find("refresh",hash);
                    if(old==null||old.n("expires")<=epoch()||old.s("state").equals("REVOKED"))return null;
                    if(old.s("state").equals("ROTATED")){revoke(old.s("family"));return null;}
                    D user=store.find("accounts",old.s("accountId"));if(user==null||!user.b("enabled"))return null;
                    store.save("refresh",hash,old.with("state","ROTATED"));return tokens(user,old.s("family"));
                });
                if(result==null)throw ApiError.unauthorized();yield ok(result);
            }
            case "logout"->{store.tx(Store.Scope.IDENTITY,()->{revoke(c.actor.family);audit(c,"LOGOUT","ACCOUNT",c.account(),"SUCCESS");return null;});yield http(204,null);}
            case "getCurrentAccount"->ok(c.actor.data.select("accountId","username","email").with("roles",List.of(c.actor.role),
                "permissions",c.admin()?List.of("admin:review","admin:harvest","admin:governance","admin:audit"):List.of("claim:write","achievement:propose","notification:read"),
                "authorizedPortalIds",store.all("portals").stream().filter(p->p.s("accountId").equals(c.account())).map(p->p.s("portalId")).toList()));
            default->throw ApiError.missing();
        };
    }
}
