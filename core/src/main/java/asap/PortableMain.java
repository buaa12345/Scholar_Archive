package asap;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;
import static asap.Settings.Role.*;

public final class PortableMain {
    public static void main(String[] args)throws Exception{
        if(args.length<1)throw new IllegalArgumentException("Specify online, search, crawl-control, crawl-executor, data-executor or gateway.");
        Settings s=Settings.env(Settings.role(args[0]));
        if(s.cloud())throw new IllegalArgumentException("Use the Spring Boot artifacts in cloud mode.");
        if(s.role()==GATEWAY){
            serve(s,new Gateway(s)::run);
            return;
        }
        Api api=new Api(s,ObjectsStore.local(s),Auth.PORTABLE,null);
        boolean worker=s.role()==CRAWL_EXECUTOR||s.role()==DATA_EXECUTOR;
        ScheduledExecutorService executor=worker||s.role()==ONLINE||s.role()==CRAWL_CONTROL?Executors.newSingleThreadScheduledExecutor():null;
        if(worker)executor.scheduleWithFixedDelay(()->{
            try{if(s.role()==CRAWL_EXECUTOR)api.worker.crawl();else api.worker.data();}
            catch(RuntimeException e){System.err.println("Worker iteration failed: "+e.getClass().getSimpleName());}
        },200,360,TimeUnit.MILLISECONDS);
        if(s.role()==ONLINE){
            executor.scheduleWithFixedDelay(api::refreshStatistics,500,5000,TimeUnit.MILLISECONDS);
            executor.scheduleWithFixedDelay(api::runDailyMaintenance,60_000,3_600_000,TimeUnit.MILLISECONDS);
        }
        if(s.role()==CRAWL_CONTROL)executor.scheduleWithFixedDelay(api::runScheduledHarvest,15_000,60_000,TimeUnit.MILLISECONDS);
        var server=serve(s,api::handle);
        Runtime.getRuntime().addShutdownHook(new Thread(()->{server.stop(1);if(executor!=null)executor.shutdownNow();api.close();}));
    }
    static HttpServer listener(Settings settings,int workers)throws java.io.IOException{
        // Keep the idle pool large enough for a burst of 300 keep-alive clients.
        System.getProperties().putIfAbsent("sun.net.httpserver.maxIdleConnections","512");
        var server=HttpServer.create(new InetSocketAddress(settings.bind(),settings.port()),512);
        // Bound queued exchanges. Apply backpressure to the dispatcher on overload.
        server.setExecutor(new ThreadPoolExecutor(workers,workers,0,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(384),new ThreadPoolExecutor.CallerRunsPolicy()));
        return server;
    }
    static HttpServer serve(Settings settings,Function<Wire.Request,Wire.Response> handler)throws java.io.IOException{
        var server=listener(settings,18);
        server.createContext("/",exchange->{
            try{
                var uri=exchange.getRequestURI();
                var headers=new LinkedHashMap<String,String>();
                exchange.getRequestHeaders().forEach((k,v)->headers.put(k,v.get(0)));
                int limit=Wire.requestBodyLimit(uri.getPath());
                byte[] input=exchange.getRequestBody().readNBytes(limit+1);
                Wire.Response r=input.length>limit?Wire.Response.json(413,
                    Json.d("code",41301,"msg","Request is too large.","data",null,"traceId",Json.id("tr_"))):
                    handler.apply(new Wire.Request(exchange.getRequestMethod(),uri.getPath(),uri.getRawQuery(),headers,input,exchange.getRemoteAddress().getAddress().getHostAddress()));
                r.headers().forEach((k,v)->exchange.getResponseHeaders().set(k,v));
                if(r.status()==204||exchange.getRequestMethod().equals("HEAD"))exchange.sendResponseHeaders(r.status(),-1);
                else {exchange.sendResponseHeaders(r.status(),r.body().length);exchange.getResponseBody().write(r.body());}
            }finally{exchange.close();}
        });
        server.start();
        System.out.println("Scholar Archive "+settings.role()+" Java "+Runtime.version().feature()+" http://"+settings.bind()+":"+settings.port());
        return server;
    }
}
