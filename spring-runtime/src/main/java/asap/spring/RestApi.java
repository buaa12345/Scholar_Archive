package asap.spring;

import asap.*;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.*;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
final class RestApi {
    private final Api api;
    RestApi(Api api){this.api=api;}

    @RequestMapping(value={"/api/v1/**","/demo/**","/healthz","/openapi.json"})
    ResponseEntity<byte[]> request(HttpServletRequest r)throws IOException{
        Map<String,String> headers=new LinkedHashMap<>();
        for(String name:Collections.list(r.getHeaderNames()))headers.put(name,r.getHeader(name));
        int limit=Wire.requestBodyLimit(r.getRequestURI());
        byte[] payload=r.getInputStream().readNBytes(limit+1);
        Wire.Response result=payload.length>limit?Wire.Response.json(413,Json.d("code",41301,"msg","Request is too large.","data",null,"traceId",Json.id("tr_"))):
            api.handle(new Wire.Request(r.getMethod(),r.getRequestURI(),r.getQueryString(),headers,payload,r.getRemoteAddr()));
        var builder=ResponseEntity.status(result.status());
        result.headers().forEach(builder::header);
        return builder.body(result.status()==204||r.getMethod().equals("HEAD")?null:result.body());
    }
}
