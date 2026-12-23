package asap;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;
import static asap.Json.*;

public final class Wire {
    public static int requestBodyLimit(String path){
        if(path.equals("/api/v1/admin/import-materials"))return ImportFiles.MAX_BYTES+1024*1024;
        return (path.equals("/api/v1/claim-materials")?11:9)*1024*1024;
    }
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
        byte[] body=r.bytes();
        byte[] opening=("--"+boundary+"\r\n").getBytes(StandardCharsets.US_ASCII);
        byte[] delimiter=("\r\n--"+boundary).getBytes(StandardCharsets.US_ASCII);
        byte[] separator={13,10,13,10};
        if(!matches(body,opening,0))throw ApiError.field("file","Invalid multipart data.");
        var out=new LinkedHashMap<String,Part>();
        int start=opening.length;
        while(start<body.length){
            int headers=indexOf(body,separator,start,Math.min(body.length,start+16388));
            if(headers<0)throw ApiError.field("file","Invalid multipart headers.");
            int end=indexOf(body,delimiter,headers+4,body.length);
            while(end>=0&&!matches(body,new byte[]{45,45},end+delimiter.length)&&
                    !matches(body,new byte[]{13,10},end+delimiter.length))
                end=indexOf(body,delimiter,end+delimiter.length,body.length);
            if(end<0)throw ApiError.field("file","Incomplete multipart content.");
            String h=new String(body,start,headers-start,StandardCharsets.UTF_8);
            var names=Pattern.compile("(?i)(?:^|[; ])name=\"([a-zA-Z0-9_-]{1,40})\"").matcher(h);
            if(!names.find())throw ApiError.field("file","Invalid part name.");
            String name=names.group(1);
            var files=Pattern.compile("(?i);\\s*filename=\"([^\"\\r\\n]{0,255})\"").matcher(h);
            var types=Pattern.compile("(?im)^Content-Type:\\s*([a-zA-Z0-9.+/-]+)").matcher(h);
            String fileName=files.find()?files.group(1).replace('\\','_').replace('/','_'):"";
            String media=types.find()?types.group(1).toLowerCase(Locale.ROOT):"";
            if(out.putIfAbsent(name,new Part(name,fileName,media,Arrays.copyOfRange(r.bytes(),headers+4,end)))!=null||out.size()>12)
                throw ApiError.field(name,"Duplicate or excessive parts.");
            start=end+delimiter.length;
            if(matches(body,new byte[]{45,45},start))return out;
            start+=2;
        }
        throw ApiError.field("file","Multipart stream did not terminate.");
    }
    private static boolean matches(byte[] data,byte[] needle,int offset){
        return offset+needle.length<=data.length&&Arrays.equals(data,offset,offset+needle.length,needle,0,needle.length);
    }
    private static int indexOf(byte[] data,byte[] needle,int start,int end){
        for(int i=start;i<=end-needle.length;i++)if(data[i]==needle[0]&&matches(data,needle,i))return i;
        return -1;
    }
    private Wire(){}
}
