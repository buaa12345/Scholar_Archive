package asap;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.DeserializationFeature;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;

public final class Json {
    private static final ObjectMapper M=new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final DateTimeFormatter SHANGHAI=DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.of("Asia/Shanghai"));
    public static final class D extends LinkedHashMap<String,Object>{
        public D(){}
        public D(Map<?,?> map){map.forEach((k,v)->put(String.valueOf(k),v));}
        public String s(String k){return get(k)==null?"":String.valueOf(get(k));}
        public String s(String k,String fallback){return get(k)==null?fallback:String.valueOf(get(k));}
        public long n(String k){return get(k) instanceof Number v?v.longValue():0;}
        public boolean b(String k){return Boolean.TRUE.equals(get(k));}
        public D o(String k){return obj(get(k));}
        public List<D> rows(String k){return list(get(k)).stream().filter(v->v instanceof Map).map(Json::obj).toList();}
        public List<String> ids(String k){return list(get(k)).stream().filter(v->v instanceof String).map(String.class::cast).distinct().toList();}
        public D select(String... keys){D d=new D();for(String k:keys)if(containsKey(k))d.put(k,get(k));return d;}
        public D with(Object...p){var out=new D(this);out.putAll(d(p));return out;}
    }
    public static D d(Object... pairs){if((pairs.length&1)!=0)throw new IllegalArgumentException("key/value pairs");var d=new D();for(int i=0;i<pairs.length;i+=2)d.put((String)pairs[i],pairs[i+1]);return d;}
    public static D obj(Object v){return v instanceof D a?a:v instanceof Map<?,?> m?new D(m):new D();}
    public static List<?> list(Object v){return v instanceof List<?> l?l:List.of();}
    public static Object parse(byte[] b){try{return M.readValue(b,Object.class);}catch(Exception e){throw ApiError.of(40001,"Invalid JSON.");}}
    public static D read(byte[] b){Object v=parse(b);if(!(v instanceof Map))throw ApiError.of(40001,"Expected a JSON object.");return obj(v);}
    public static byte[] bytes(Object d){try{return M.writeValueAsBytes(d);}catch(Exception e){throw new IllegalStateException("JSON encode",e);}}
    public static String stringify(Object v){return new String(bytes(v),StandardCharsets.UTF_8);}
    public static String sha(byte[] b){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));}catch(Exception e){throw new IllegalStateException(e);}}
    public static String sha(String s){return sha(s.getBytes(StandardCharsets.UTF_8));}
    private static Object canon(Object v){
        if(v instanceof Map<?,?> m){var sorted=new TreeMap<String,Object>();m.forEach((k,x)->sorted.put(String.valueOf(k),canon(x)));return sorted;}
        if(v instanceof List<?> l)return l.stream().map(Json::canon).toList();return v;
    }
    public static String signature(Object v){return sha(bytes(canon(v)));}
    public static String time(){return time(System.currentTimeMillis());}
    public static String time(long epoch){return SHANGHAI.format(Instant.ofEpochMilli(epoch));}
    public static String id(String prefix){return prefix+UUID.randomUUID();}
    public static String lower(String s){return s==null?"":java.text.Normalizer.normalize(s,java.text.Normalizer.Form.NFKC).strip().toLowerCase(Locale.ROOT);}
    public static String clean(String s,int max){String a=s==null?"":s.replaceAll("<[^>]*>"," ").replaceAll("[\\p{Cc}\\s]+"," ").strip();return a.substring(0,Math.min(max,a.length()));}
    public static boolean includes(String s,String q){return lower(s).contains(lower(q));}
    public static String https(String value){
        try{var uri=java.net.URI.create(value);return "https".equals(uri.getScheme())&&uri.getHost()!=null&&uri.getUserInfo()==null?uri.toString():null;}
        catch(Exception e){return null;}
    }
    private Json(){}
}
