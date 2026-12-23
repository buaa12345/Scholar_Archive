package asap;

import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import static asap.Json.*;
import static asap.Wire.*;

final class Gateway{
    final Path site;final HttpClient http=HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(3)).build();
    final int portOffset;
    Gateway(Settings settings){
        site=settings.site().toAbsolutePath().normalize();
        portOffset=Integer.parseInt(Settings.get("ASAP_PORT_OFFSET","0"));
    }
    Response run(Request req){
        String path=req.path();
        try{
            if(path.equals("/healthz"))return Response.json(200,d("status","UP","role","GATEWAY","runtime","JAVA17"));
            if(path.startsWith("/api/")||path.startsWith("/demo/")||path.equals("/openapi.json")){
                int port=switch(Contract.owner(path)){case SEARCH->4332;case CRAWL_CONTROL->4333;default->4331;};
                long timeout=path.equals("/api/v1/admin/import-materials")?180:36;
                var built=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+(port+portOffset)+path+(req.query()==null?"":"?"+req.query()))).timeout(Duration.ofSeconds(timeout));
                for(String h:List.of("Authorization","Content-Type","Origin","Idempotency-Key","X-Trace-Id","Accept")){
                    if(!req.h(h).isEmpty())built.header(h,req.h(h));
                }
                var call=built.method(req.method(),req.bytes().length==0?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofByteArray(req.bytes())).build();
                var from=http.send(call,HttpResponse.BodyHandlers.ofByteArray());
                var headers=new LinkedHashMap<String,String>();
                for(String h:List.of("Content-Type","Location","Retry-After","X-Trace-Id","WWW-Authenticate","Content-Disposition","Cache-Control",
                    "Referrer-Policy","Content-Security-Policy","X-Content-Type-Options"))from.headers().firstValue(h).ifPresent(v->headers.put(h,v));
                return new Response(from.statusCode(),headers,from.body());
            }
            if(!req.method().equals("GET")&&!req.method().equals("HEAD"))return new Response(405,Map.of(),new byte[0]);
            if(path.equals("/auth/orcid/callback"))path="/reference/index.html";
            if(path.equals("/"))path=Files.isRegularFile(site.resolve("index.html"))?"/index.html":"/reference/index.html";
            if(!path.matches("/[A-Za-z0-9_.-]+(?:/[A-Za-z0-9_.-]+)*")||path.contains(".."))return new Response(404,Map.of(),new byte[0]);
            String type=path.substring(path.lastIndexOf('.')+1);
            String mime=switch(type){case "html"->"text/html; charset=utf-8";case "css"->"text/css; charset=utf-8";case "mjs","js"->"text/javascript; charset=utf-8";case "png"->"image/png";case "svg"->"image/svg+xml";default->null;};
            Path file=site.resolve(path.substring(1)).normalize();
            if(mime==null||!file.startsWith(site))return new Response(404,Map.of(),new byte[0]);
            if(!Files.isRegularFile(file))return new Response(404,Map.of(),new byte[0]);
            return Response.raw(200,mime,req.method().equals("HEAD")?new byte[0]:Files.readAllBytes(file)).add(Map.of(
                "Cache-Control","no-store","X-Content-Type-Options","nosniff","Referrer-Policy","no-referrer",
                "Content-Security-Policy","default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; object-src 'none'; frame-ancestors 'none'; form-action 'self'; img-src 'self' data:"));
        }catch(IOException|InterruptedException|IllegalArgumentException ex){if(ex instanceof InterruptedException)Thread.currentThread().interrupt();return Response.json(503,
            d("code",50301,"msg","The destination Java service is unavailable.","data",null,"traceId",id("tr_")));}
    }
}
