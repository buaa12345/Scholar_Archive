package asap;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import com.fasterxml.jackson.databind.util.RawValue;
import static asap.Json.*;

/** One instance per immutable public reader. Never used by the account or demo APIs. */
final class PublicQueries {
    record Key(String operation,String path,String parameters){}
    interface Lookup { D run() throws IOException; }
    private final Semaphore cpu=new Semaphore(3,true);
    private final Map<Key,FutureTask<String>> pending=new ConcurrentHashMap<>();
    private final LinkedHashMap<Key,String> pages=new LinkedHashMap<>(64,.75f,true);
    private static final int MAX_CHARS=8*1024*1024;
    private int chars;

    private synchronized String cached(Key key){return pages.get(key);}
    private synchronized void retain(Key key,String value){
        if(value.length()>MAX_CHARS/8)return;
        String previous=pages.put(key,value);
        chars+=value.length()-(previous==null?0:previous.length());
        var oldest=pages.values().iterator();
        while(chars>MAX_CHARS||pages.size()>256){
            chars-=oldest.next().length();
            oldest.remove();
        }
    }
    private static ApiError busy(){return ApiError.retry(50301,"Busy. Try again shortly.",1);}
    private String compute(Key key,Lookup work)throws IOException{
        String hit=cached(key);
        if(hit!=null)return hit;
        try{
            if(!cpu.tryAcquire(3,TimeUnit.SECONDS))throw busy();
        }catch(InterruptedException e){Thread.currentThread().interrupt();throw busy();}
        try{
            String data=stringify(work.run());
            retain(key,data);
            return data;
        }finally{cpu.release();}
    }
    RawValue get(Key key,Lookup work)throws IOException{
        String hit=cached(key);
        if(hit!=null)return new RawValue(hit);
        var mine=new FutureTask<>(()->compute(key,work));
        var running=pending.putIfAbsent(key,mine);
        try{
            if(running==null)mine.run();
            // Share only server-serialized data. Each response still gets a fresh trace ID.
            return new RawValue((running==null?mine:running).get(25,TimeUnit.SECONDS));
        }catch(InterruptedException e){Thread.currentThread().interrupt();throw busy();}
        catch(TimeoutException e){throw busy();}
        catch(ExecutionException e){
            if(e.getCause() instanceof ApiError failure)throw failure;
            throw new IOException(e.getCause());
        }finally{if(running==null)pending.remove(key,mine);}
    }
}
