package asap;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.net.URI;
import java.util.*;
import static asap.Json.*;
import static org.junit.jupiter.api.Assertions.*;

class IdentityIntegrationTest {
    @TempDir Path root;
    Store store;
    Auth auth;
    Records records;
    Settings settings;
    final String callback="https://archive.example.invalid/auth/orcid/callback";
    final String address="person@example.invalid";
    final Auth.Actor scholar=new Auth.Actor("applicant","SCHOLAR","jwt","session",d("email",address));

    @BeforeEach void init(){
        settings=new Settings(Settings.Role.ONLINE,root,root,root,true,false,false,"127.0.0.1",0,
            "","","","","","","","file","","","","","","",false,"","https://archive.example.invalid",false);
        store=new Store.Filesystem(root);
        auth=new Auth(store,settings,Auth.PORTABLE);
        records=new Records(store,settings);
        store.save("scholars","S1",d("scholarId","S1","name","Example","verificationEmails",List.of(address)));
    }
    private Wire.Call call(String op,Auth.Actor actor,D path,D body){
        return new Wire.Call(new Wire.Request("POST","/test",null,Map.of(),new byte[0],"127.0.0.1"),op,"test",path,d(),body,Map.of(),actor);
    }
    @Test void existingAdministratorCanAddOneIndependentAppealReviewer(){
        String first=Auth.secret(18),second=Auth.secret(18);
        assertThrows(IllegalStateException.class,()->auth.bootstrap("first",first,"FIRST",second));
        assertThrows(IllegalStateException.class,()->auth.bootstrap("first",first,"second",first));
        assertTrue(store.all("accounts").isEmpty());
        auth.bootstrap("first",first,"","");
        assertThrows(IllegalStateException.class,()->auth.bootstrap("","","second",first));
        auth.bootstrap("","","second",second);
        auth.bootstrap("first",first,"second",second);
        var admins=store.all("accounts");
        assertEquals(2,admins.size());
        assertTrue(admins.stream().allMatch(a->a.b("enabled")&&a.s("role").equals("ADMIN")));
        var a=new Auth.Actor(admins.get(0).s("accountId"),"ADMIN","","",d());
        var b=new Auth.Actor(admins.get(1).s("accountId"),"ADMIN","","",d());
        var portal=new Portal(store,records,new Evidence(store,records,null,auth,settings,null,"","",false,callback,null),auth);
        store.save("portals","P1",d("scholarId","S1","portalId","P1","bindingStatus","UNCLAIMED"));
        D path=d("claimId","C1");
        store.save("claims","C1",path.with("accountId",scholar.id(),"scholarId","S1","portalId","P1","status","PENDING_REVIEW","version",1));
        D reject=d("expectedVersion",1,"decision","REJECT","comment","Missing evidence");
        portal.run(call("reviewClaim",a,path,reject));
        portal.run(call("appealClaim",scholar,path,d("expectedVersion",2,"reason","Review the submitted evidence")));
        portal.run(call("acceptClaimAppeal",b,path,d("expectedVersion",3)));
        D approve=d("expectedVersion",4,"decision","APPROVE","checkedItems",List.of("EMAIL","IDENTITY","REPRESENTATIVE_WORKS"));
        assertEquals(403,assertThrows(ApiError.class,()->portal.run(call("reviewClaim",a,path,approve))).status());
        assertEquals("APPROVED",obj(portal.run(call("reviewClaim",b,path,approve)).value()).s("status"));
    }
    @Test void sandboxExchangeIsBoundToSessionStateAndRedirect(){
        var issued=new ArrayList<String>();
        var evidence=new Evidence(store,records,null,auth,settings,null,"test-id","fake+/secret",true,callback,(endpoint,form)->{
            assertEquals("https://sandbox.orcid.org/oauth/token",endpoint.toString());
            var params=Wire.parameters(form);
            assertEquals(List.of("fake+/secret"),params.get("client_secret"));
            assertEquals(List.of(callback),params.get("redirect_uri"));
            assertEquals(List.of("authorization_code"),params.get("grant_type"));
            issued.addAll(params.get("code"));
            return d("orcid","0000-0002-1825-0097");
        });
        D request=d("scholarId","S1","redirectUri",callback);
        assertThrows(ApiError.class,()->evidence.run(call("createOrcidAuthorization",scholar,d(),request.with("redirectUri","https://example.invalid"))));
        D start=obj(evidence.run(call("createOrcidAuthorization",scholar,d(),request)).value());
        URI url=URI.create(start.s("authorizationUrl"));
        assertEquals("sandbox.orcid.org",url.getHost());
        assertEquals("/oauth/authorize",url.getPath());
        var params=Wire.parameters(url.getRawQuery());
        assertEquals(List.of("/authenticate"),params.get("scope"));
        assertFalse(params.containsKey("client_secret"));
        D proof=request.with("authorizationId",start.s("authorizationId"),"authorizationCode","a+b","state",params.get("state").get(0));
        assertThrows(ApiError.class,()->evidence.run(call("verifyClaimOrcid",scholar,d(),proof.with("state","bad"))));
        var wrongSession=new Auth.Actor("applicant","SCHOLAR","","another",d());
        assertThrows(ApiError.class,()->evidence.run(call("verifyClaimOrcid",wrongSession,d(),proof)));
        var verify=call("verifyClaimOrcid",scholar,d(),proof);
        assertTrue(obj(evidence.run(verify).value()).b("verified"));
        assertThrows(ApiError.class,()->evidence.run(verify));
        assertEquals(List.of("a+b"),issued);
        assertThrows(IllegalStateException.class,()->new Evidence(store,records,null,auth,settings,null,"id","",true,callback,null));
        var disabled=new Evidence(store,records,null,auth,settings,null,"","",false,callback,null);
        assertEquals(503,assertThrows(ApiError.class,()->disabled.run(call("createOrcidAuthorization",scholar,d(),request))).status());
    }
    @Test void emailProofIsSingleUseAndFailureDoesNotLeaveAChallenge(){
        var sent=new ArrayList<String>();
        var evidence=new Evidence(store,records,null,auth,settings,(id,to,code)->{
            assertEquals(address,to);sent.add(code);
        },"","",false,callback,null);
        D request=d("scholarId","S1","email",address);
        D start=obj(evidence.run(call("createEmailVerification",scholar,d(),request)).value());
        var check=call("verifyClaimEmail",scholar,start,d("code",sent.get(0)));
        assertTrue(obj(evidence.run(check).value()).b("verified"));
        assertThrows(ApiError.class,()->evidence.run(check));
        var disabled=new Evidence(store,records,null,auth,settings,null,"","",false,callback,null);
        var another=new Auth.Actor("second","SCHOLAR","","session",d());
        assertEquals(503,assertThrows(ApiError.class,()->disabled.run(call("createEmailVerification",another,d(),request))).status());
        assertEquals(1,store.all("emailChallenge").size());
    }
}
