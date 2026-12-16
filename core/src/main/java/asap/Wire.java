package asap;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;
import static asap.Json.*;

public final class Wire {
    public record Request(String method,String path,String query,Map<String,String> headers,byte[] bytes,String remote){
        public Request{
            var h=new TreeMap<String,String>(String.CASE_INSENSITIVE_ORDER);h.putAll(headers);headers=h;
        }
        public String h(String key){return headers.getOrDefault(key,"");}
    }
    public record Response(int status,Map<String,String> headers,byte[] body){
        public Response add(Map<String,String> extra){var h=new LinkedHashMap<>(headers);h.putAll(extra);return new Response(status,h,body);}
        public static Response json(int status,Object value){return new Response(status,Map.of("Content-Type","application/json; charset=utf-8"),Json.bytes(value));}
        public static Response raw(int status,String type,byte[] bytes){return new Response(status,Map.of("Content-Type",type),bytes);}
    }
    public record Part(String name,String fileName,String media,byte[] body){}
    public static final class Call{
        public final Request req;
        public final String op,trace;
        public final D p,q;
        public final D body;
        public final Map<String,Part> form;
        public final Auth.Actor actor;
        Call(Request req,String op,String trace,D p,D q,D body,Map<String,Part> form,Auth.Actor actor){
            this.req=req;this.op=op;this.trace=trace;this.p=p;this.q=q;this.body=body;this.form=form;this.actor=actor;
        }
        public String account(){if(actor==null)throw ApiError.unauthorized();return actor.id();}
        public boolean admin(){return actor!=null&&actor.role().equals("ADMIN");}
        public Part part(String key){var part=form.get(key);if(part==null||part.body().length==0)throw ApiError.field(key,"This field is required.");return part;}
        public String textPart(String key){return new String(part(key).body(),StandardCharsets.UTF_8);}
    }
    public record Result(int status,Object value,Map<String,String> headers,Response raw){
        public static Result ok(Object v){return new Result(200,v,Map.of(),null);}
        public static Result http(int st,Object v){return new Result(st,v,Map.of(),null);}
        public static Result at(int st,Object v,String where){return new Result(st,v,Map.of("Location",where),null);}
        public static Result pass(Response r){return new Result(r.status(),null,Map.of(),r);}
    }
    static String decode(String s){try{return URLDecoder.decode(s,StandardCharsets.UTF_8);}catch(IllegalArgumentException e){throw ApiError.field("query","Invalid URL escape.");}}
    static Map<String,List<String>> parameters(String q){
        var out=new LinkedHashMap<String,List<String>>();
        if(q==null||q.isBlank())return out;
        if(q.length()>12288)throw ApiError.field("query","Query string too long.");
        for(String pair:q.split("&")){
            String[] kv=pair.split("=",2);
            out.computeIfAbsent(decode(kv[0]),k->new ArrayList<>()).add(kv.length>1?decode(kv[1]):"");
        }return out;
    }
    static Map<String,Part> multipart(Request r){
        var m=Pattern.compile("boundary=(?:\"([^\"]{1,70})\"|([^;\\s]{1,70}))").matcher(r.h("Content-Type"));
        if(!m.find())throw ApiError.field("file","Invalid multipart boundary.");
        String boundary=m.group(1)!=null?m.group(1):m.group(2);
        if(!boundary.matches("[\\x21-\\x7e]{1,70}"))throw ApiError.field("file","Invalid multipart boundary.");
        String text=new String(r.bytes(),StandardCharsets.ISO_8859_1), delimiter="--"+boundary;
        if(!text.startsWith(delimiter+"\r\n"))throw ApiError.field("file","Invalid multipart data.");
        var out=new LinkedHashMap<String,Part>();
        int start=delimiter.length()+2;
        while(start<text.length()){
            int headers=text.indexOf("\r\n\r\n",start);
            if(headers<0||headers-start>16384)throw ApiError.field("file","Invalid multipart headers.");
            int end=text.indexOf("\r\n"+delimiter,headers+4);
            if(end<0)throw ApiError.field("file","Incomplete multipart content.");
            String h=text.substring(start,headers);
            var names=Pattern.compile("(?i)(?:^|[; ])name=\"([a-zA-Z0-9_-]{1,40})\"").matcher(h);
            if(!names.find())throw ApiError.field("file","Invalid part name.");
            String name=names.group(1);
            var files=Pattern.compile("(?i);\\s*filename=\"([^\"\\r\\n]{0,255})\"").matcher(h);
            var types=Pattern.compile("(?im)^Content-Type:\\s*([a-zA-Z0-9.+/-]+)").matcher(h);
            String fileName=files.find()?files.group(1).replace('\\','_').replace('/','_'):"";
            String media=types.find()?types.group(1).toLowerCase(Locale.ROOT):"";
            if(out.putIfAbsent(name,new Part(name,fileName,media,Arrays.copyOfRange(r.bytes(),headers+4,end)))!=null||out.size()>12)
                throw ApiError.field(name,"Duplicate or excessive parts.");
            start=end+2+delimiter.length();
            if(text.startsWith("--",start))return out;
            if(!text.startsWith("\r\n",start))throw ApiError.field("file","Invalid multipart delimiter.");
            start+=2;
        }
        throw ApiError.field("file","Multipart stream did not terminate.");
    }
    private Wire(){}
}
