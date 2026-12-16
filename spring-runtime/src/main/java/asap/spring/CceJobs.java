package asap.spring;

import asap.*;
import asap.Json.D;
import javax.net.ssl.*;
import java.io.InputStream;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.*;
import static asap.Json.*;

final class CceJobs {
    private static final Path SA=Path.of("/var/run/secrets/kubernetes.io/serviceaccount");
    private final Api api;
    private final HttpClient client;
    private final URI jobs;
    private final Map<String,Long> attempted=new HashMap<>();
    private final String crawlImage,imageData;
    CceJobs(Api api){
        this.api=api;
        try{
            String ns=Files.readString(SA.resolve("namespace")).strip();
            if(!ns.matches("[a-z0-9][a-z0-9-]{0,62}"))throw new IllegalArgumentException("Invalid CCE namespace");
            crawlImage=required("ASAP_CRAWL_WORKER_IMAGE");imageData=required("ASAP_DATA_WORKER_IMAGE");
            jobs=URI.create("https://kubernetes.default.svc/apis/batch/v1/namespaces/"+ns+"/jobs");
            KeyStore ca=KeyStore.getInstance(KeyStore.getDefaultType());ca.load(null);
            try(InputStream in=Files.newInputStream(SA.resolve("ca.crt"))){
                ca.setCertificateEntry("cce",CertificateFactory.getInstance("X.509").generateCertificate(in));
            }
            var factory=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());factory.init(ca);
            var ssl=SSLContext.getInstance("TLS");ssl.init(null,factory.getTrustManagers(),null);
            client=HttpClient.newBuilder().sslContext(ssl).connectTimeout(Duration.ofSeconds(4)).followRedirects(HttpClient.Redirect.NEVER).build();
        }catch(Exception e){throw new IllegalStateException("Cannot initialize namespace-scoped CCE Job dispatcher",e);}
    }
    private static String required(String name){
        var v=System.getenv(name);
        if(v==null||v.isBlank()||v.contains("CHANGE_ME")||v.contains("example.invalid"))throw new IllegalArgumentException("Configure "+name);
        return v;
    }
    static String jobName(D r){return "asap-"+(r.s("worker").equals("crawl-executor")?"crawl-":"data-")+sha(r.s("taskId")+":"+r.n("attempt")).substring(0,20);}
    static D manifest(D r,String image){
        String worker=r.s("worker"),job=jobName(r);
        List<D> variables=List.of(d("name","ASAP_ONCE","value","true"),d("name","ASAP_JOB_ID","value",r.s("taskId")),
            d("name","ASAP_DB_MIGRATE","value","false"),d("name","ASAP_SEED","value","false"));
        D container=d("name",worker,"image",image,"imagePullPolicy","IfNotPresent","env",variables,
            "envFrom",List.of(d("configMapRef",d("name","asap-settings")),d("secretRef",d("name","asap-data-access"))),
            "resources",d("requests",d("cpu","100m","memory","192Mi"),"limits",d("cpu","1","memory","512Mi")),
            "volumeMounts",List.of(d("name","jwt-public","mountPath","/run/asap/public","readOnly",true)),
            "securityContext",d("allowPrivilegeEscalation",false,"capabilities",d("drop",List.of("ALL"))));
        D spec=d("restartPolicy","Never","automountServiceAccountToken",false,
            "imagePullSecrets",List.of(d("name","swr-pull")),"securityContext",d("runAsNonRoot",true,"runAsUser",10001,"seccompProfile",d("type","RuntimeDefault")),
            "containers",List.of(container),"volumes",List.of(d("name","jwt-public","secret",d("secretName","asap-jwt-public"))));
        return d("apiVersion","batch/v1","kind","Job","metadata",d("name",job,"labels",d("app.kubernetes.io/part-of","scholar-archive","asap-worker",worker)),
            "spec",d("backoffLimit",1,"ttlSecondsAfterFinished",300,"activeDeadlineSeconds",230,
                "template",d("metadata",d("labels",d("app.kubernetes.io/name",worker,"asap-runtime","batch")),"spec",spec)));
    }
    void tick(){
        try{
            long now=System.currentTimeMillis();
            attempted.entrySet().removeIf(e->e.getValue()<=now);
            for(D job:api.workerJobs()){
                String name=jobName(job);
                if(attempted.containsKey(name))continue;
                String token=Files.readString(SA.resolve("token")).strip();
                D payload=manifest(job,job.s("worker").equals("crawl-executor")?crawlImage:imageData);
                var request=HttpRequest.newBuilder(jobs).timeout(Duration.ofSeconds(6)).header("Authorization","Bearer "+token)
                    .header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofByteArray(Json.bytes(payload))).build();
                var reply=client.send(request,HttpResponse.BodyHandlers.discarding());
                attempted.put(name,now+(reply.statusCode()==201||reply.statusCode()==409?20000:5000));
                if(reply.statusCode()!=201&&reply.statusCode()!=409)System.err.println("CCE did not accept "+name+" (HTTP "+reply.statusCode()+")");
            }
        }catch(InterruptedException ex){Thread.currentThread().interrupt();}
        catch(Exception ex){System.err.println("CCE dispatcher iteration failed: "+ex.getClass().getSimpleName());}
    }
}
