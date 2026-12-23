package asap;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;
import static asap.Json.*;

public final class Contract{
    record Route(String method,String path,String op,Settings.Role owner,Pattern pattern,List<String> names,D doc,boolean bearer,boolean optional,boolean idem){}
    record Match(Route route,D p){}
    final D document;
    final List<Route> routes;
    public Contract(Path path){
        try{
            byte[] raw=Files.exists(path)?Files.readAllBytes(path):resource();
            document=Json.read(raw);
        }catch(IOException e){throw new IllegalStateException("Cannot load API contract",e);}
        var parsed=new ArrayList<Route>();
        document.o("paths").forEach((pathName,methods)->obj(methods).forEach((m,any)->{
            var doc=obj(any);
            if(doc.s("operationId").isEmpty())return;
            var names=new ArrayList<String>();var fragments=new ArrayList<String>();
            for(String segment:pathName.split("/",-1)){
                if(!segment.startsWith("{"))fragments.add(Pattern.quote(segment));
                else{names.add(segment.substring(1,segment.length()-1));fragments.add("([^/]+)");}
            }
            boolean bearer=doc.rows("security").stream().anyMatch(x->x.containsKey("bearerAuth"));
            boolean optional=bearer&&doc.rows("security").stream().anyMatch(Map::isEmpty);
            boolean idem=doc.rows("parameters").stream().map(this::resolve).anyMatch(x->x.s("name").equalsIgnoreCase("Idempotency-Key")&&x.b("required"));
            parsed.add(new Route(m.toUpperCase(Locale.ROOT),pathName,doc.s("operationId"),owner(pathName),
                Pattern.compile("^"+String.join("/",fragments)+"$"),List.copyOf(names),doc,bearer,optional,idem));
        }));
        routes=parsed.stream().sorted(Comparator.comparingInt(r->r.names.size())).toList();
    }
    private static byte[] resource()throws IOException{
        try(var in=Contract.class.getResourceAsStream("/contract/openapi.json")){
            if(in==null)throw new IOException("Missing contract/openapi.json");
            return in.readAllBytes();
        }
    }
    public static Settings.Role owner(String path){
        if(path.startsWith("/api/v1/search/")||path.startsWith("/api/v1/achievements/"))return Settings.Role.SEARCH;
        if(path.startsWith("/api/v1/admin/crawl-tasks")||path.startsWith("/api/v1/tasks/")
            ||path.startsWith("/api/v1/admin/data-sources")||path.startsWith("/api/v1/admin/import-materials")
            ||path.startsWith("/api/v1/admin/governance-records")||path.startsWith("/api/v1/admin/index-reconciliation")
            ||path.startsWith("/api/v1/admin/achievement-sources/"))return Settings.Role.CRAWL_CONTROL;
        return Settings.Role.ONLINE;
    }
    Match match(String method,String path){
        for(Route route:routes){
            if(!route.method.equals(method))continue;
            var m=route.pattern.matcher(path);
            if(!m.matches())continue;
            D p=d();
            for(int i=0;i<route.names.size();i++){
                String key=m.group(i+1);
                if(!key.matches("[A-Za-z0-9_.:-]{1,256}")||key.equals(".")||key.equals(".."))throw ApiError.field(route.names.get(i),"Invalid resource identifier.");
                p.put(route.names.get(i),key);
            }
            return new Match(route,p);
        }
        throw ApiError.missing();
    }
    D resolve(D definition){
        if(!definition.containsKey("$ref"))return definition;
        D node=document;
        String address=definition.s("$ref");if(!address.startsWith("#/"))throw new IllegalStateException("Only local schema references are allowed");
        for(String segment:address.substring(2).split("/"))node=node.o(segment.replace("~1","/").replace("~0","~"));
        return node;
    }
    D query(Route r,Map<String,List<String>> given){
        D out=d();
        for(var x:r.doc.rows("parameters")){
            D p=resolve(x);if(!p.s("in").equals("query"))continue;
            String key=p.s("name");D schema=resolve(p.o("schema"));var values=given.get(key);
            if(values==null){
                if(p.b("required"))throw ApiError.field(key,"Required.");
                if(schema.containsKey("default"))out.put(key,schema.get("default"));
                continue;
            }
            if(schema.s("type").equals("array")){
                D child=resolve(schema.o("items"));
                var array=values.stream().map(v->converted(v,child,key)).toList();
                out.put(key,validate(array,schema,key));
            }else{
                if(values.size()!=1)throw ApiError.field(key,"Supply one value.");
                out.put(key,validate(converted(values.get(0),schema,key),schema,key));
            }
        }
        long page=out.containsKey("page")?out.n("page"):1,size=out.containsKey("pageSize")?out.n("pageSize"):20;
        if(size<1||size>100||page<1)throw ApiError.field("page","Expected positive pagination, with pageSize at most 100.");
        if(out.n("yearFrom")>0&&out.n("yearTo")>0&&out.n("yearTo")<out.n("yearFrom"))throw ApiError.of(40002,"End year must not be before start year.");
        return out;
    }
    private Object converted(String value,D schema,String key){
        try{return switch(schema.s("type")){
            case "integer"->Long.parseLong(value);
            case "number"->Double.parseDouble(value);
            case "boolean"->{if(!List.of("true","false").contains(value))throw ApiError.field(key,"Enter true or false.");yield Boolean.parseBoolean(value);}
            default->value;
        };}catch(NumberFormatException ex){throw ApiError.field(key,"Enter a valid number.");}
    }
    D request(Route route,Wire.Request r,Map<String,Wire.Part> form){
        D def=route.doc.o("requestBody");
        if(def.isEmpty())return d();
        String content=r.h("Content-Type").split(";",2)[0].trim().toLowerCase(Locale.ROOT);
        D media=def.o("content").o(content);
        if(media.isEmpty())throw ApiError.of(41501,"Unsupported request format.");
        Object value;
        if(content.equals("multipart/form-data")){
            D parts=d();form.forEach((n,p)->parts.put(n,p.fileName().isEmpty()?new String(p.body(),java.nio.charset.StandardCharsets.UTF_8):p));
            value=parts;
        }else{
            if(r.bytes().length==0)throw ApiError.field("body","Required.");
            value=Json.read(r.bytes());
        }
        return obj(validate(value,media.o("schema"),"body"));
    }
    private Object validate(Object input,D def,String key){
        if(input==null&&def.b("nullable"))return null;
        D s=resolve(def);
        if(input==null&&s.b("nullable"))return null;
        var variants=s.rows("allOf");
        if(!variants.isEmpty()){
            Object v=input;
            for(D x:variants)v=validate(v,x,key);
            return v;
        }
        if(!list(s.get("enum")).isEmpty()&&!list(s.get("enum")).contains(input))throw ApiError.field(key,"Choose a supported value.");
        return switch(s.s("type")){
            case "object" -> {
                if(!(input instanceof Map<?,?>))throw ApiError.field(key,"Expected an object.");
                D value=new D(obj(input)), fields=s.o("properties");
                for(Object f:list(s.get("required")))if(!value.containsKey(String.valueOf(f)))throw ApiError.field(key+"."+f,"Required.");
                if(Boolean.FALSE.equals(s.get("additionalProperties")))
                    for(String f:value.keySet())if(!fields.containsKey(f))throw ApiError.field(key+"."+f,"Field is not accepted.");
                fields.forEach((name,a)->{
                    D rule=resolve(obj(a));
                    if(value.containsKey(name))value.put(name,validate(value.get(name),obj(a),key+"."+name));
                    else if(rule.containsKey("default"))value.put(name,rule.get("default"));
                });yield value;
            }
            case "array" -> {
                if(!(input instanceof List<?> a))throw ApiError.field(key,"Expected an array.");
                limit(key,a.size(),s,"minItems","maxItems");
                yield a.stream().map(v->validate(v,s.o("items"),key)).toList();
            }
            case "integer","number" -> {
                if(!(input instanceof Number n)||!Double.isFinite(n.doubleValue())||
                    (s.s("type").equals("integer")&&n.doubleValue()!=Math.rint(n.doubleValue())))throw ApiError.field(key,"Expected a valid number.");
                limit(key,n.doubleValue(),s,"minimum","maximum");yield n;
            }
            case "boolean" -> {if(!(input instanceof Boolean))throw ApiError.field(key,"Expected a boolean.");yield input;}
            case "string" -> {
                if(input instanceof Wire.Part p&&s.s("format").equals("binary"))yield p;
                if(!(input instanceof String v))throw ApiError.field(key,"Expected text.");
                limit(key,v.length(),s,"minLength","maxLength");
                if(!s.s("pattern").isEmpty()&&!Pattern.compile(s.s("pattern")).matcher(v).find())throw ApiError.field(key,"Invalid text format.");
                if(s.s("format").equals("email")&&!v.matches("[^\\s@]+@[^\\s@]+\\.[^\\s@]+"))throw ApiError.field(key,"Invalid email address.");
                yield v;
            }
            default -> input;
        };
    }
    private void limit(String key,double value,D s,String min,String max){
        if(s.get(min) instanceof Number v&&value<v.doubleValue()||s.get(max) instanceof Number w&&value>w.doubleValue())
            throw ApiError.field(key,"Outside the permitted range.");
    }
}
