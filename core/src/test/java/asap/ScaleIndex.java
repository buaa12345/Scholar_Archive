package asap;

import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import static asap.Json.*;

/** Consume only the derived, atomic shards of a scale fixture on an isolated local cluster. */
public final class ScaleIndex {
    private static final HttpClient HTTP=HttpClient.newHttpClient();
    private static D send(String method,String url,byte[] body)throws Exception{
        var reply=HTTP.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofMinutes(1))
            .header("Content-Type",url.contains("_bulk")?"application/x-ndjson":"application/json")
            .method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofByteArray(body))
            .build(),HttpResponse.BodyHandlers.ofByteArray());
        D parsed=Json.read(reply.body());
        if(reply.statusCode()!=200||parsed.b("errors"))throw new IllegalStateException("Scale index failed: "+reply.statusCode()+" "+parsed.s("error"));
        return parsed;
    }
    public static void main(String[] args)throws Exception{
        Settings s=Settings.env(Settings.Role.DATA_EXECUTOR);
        int count=Integer.parseInt(args[0]);
        if(!s.css().matches("http://127[.]0[.]0[.]1:[0-9]+")||!s.cssIndex().equals("asap-scale-v1")||
            !send("GET",s.css(),null).s("cluster_name").equals("asap-scale-synthetic"))throw new IllegalArgumentException("Disposable cluster required");
        String base=s.css()+"/"+s.cssIndex();
        new Index.Css(s).initialize();
        send("PUT",base+"/_settings",bytes(d("index",d("number_of_replicas",0,"refresh_interval","-1"))));
        try{
            for(int page=0;page<(count+999)/1000;page++){
                Path file=Path.of(args[1],page+".ndjson");
                long until=System.nanoTime()+Duration.ofMinutes(5).toNanos();
                while(!Files.isRegularFile(file)){
                    if(System.nanoTime()>until)throw new IllegalStateException("Timed out waiting for published page "+page);
                    Thread.sleep(300);
                }
                send("POST",base+"/_bulk?filter_path=errors",Files.readAllBytes(file));
                if(page%25==0)System.out.println(time()+" indexed page "+page);
            }
        }finally{
            send("PUT",base+"/_settings",bytes(d("index",d("refresh_interval","1s"))));
            send("POST",base+"/_refresh",null);
        }
        if(send("GET",base+"/_count",null).n("count")!=count)throw new IllegalStateException("Wrong index count");
        System.out.println(time()+" confirmed "+count);
    }
}
