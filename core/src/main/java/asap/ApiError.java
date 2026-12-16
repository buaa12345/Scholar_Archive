package asap;

import java.util.List;
import java.util.Map;
import static asap.Json.*;

public final class ApiError extends RuntimeException {
    public final int code;
    public final List<D> fields;
    public final Map<String,String> headers;
    private ApiError(int code,String message,List<D> fields,Map<String,String> headers){
        super(message);this.code=code;this.fields=fields;this.headers=headers;
    }
    public int status(){return code/100;}
    public static ApiError of(int code,String message){return new ApiError(code,message,List.of(),Map.of());}
    public static ApiError field(String key,String message){return new ApiError(40001,"Invalid request.",List.of(d("field",key,"reason",message)),Map.of());}
    public static ApiError retry(int code,String message,long seconds){return new ApiError(code,message,List.of(),Map.of("Retry-After",Long.toString(Math.max(1,seconds))));}
    public static ApiError unavailable(){return of(50301,"A required service is temporarily unavailable.");}
    public static ApiError missing(){return of(40401,"This resource does not exist or is not accessible.");}
    public static ApiError denied(){return of(40301,"You do not have permission for this action.");}
    public static ApiError unauthorized(){return of(40101,"Sign-in credentials are invalid or expired.");}
    public static ApiError conflict(String s){return of(40901,s);}
    public static void version(D row,long expected){if(row.n("version")!=expected)throw of(40902,"The record changed. Refresh before trying again.");}
}
