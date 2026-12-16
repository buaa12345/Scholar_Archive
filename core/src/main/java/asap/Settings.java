package asap;

import java.nio.file.Path;
import java.util.Locale;

public record Settings(Role role,Path data,Path site,Path contract,boolean cloud,boolean seed,
    boolean migrate,String bind,int port,String jdbc,String dbUser,String dbPassword,String css,String cssIndex,
    String cssUser,String cssPassword,String blobMode,String obsEndpoint,String obsBucket,String obsAccess,String obsSecret,
    String signingKey,String verifyKey,boolean once,String jobId,String baseUrl,boolean liveSources) {
    public enum Role { ONLINE,SEARCH,CRAWL_CONTROL,CRAWL_EXECUTOR,DATA_EXECUTOR,GATEWAY }
    static String get(String key,String fallback){String v=System.getenv(key);return v==null?fallback:v;}
    static boolean on(String key,boolean def){return "true".equalsIgnoreCase(get(key,Boolean.toString(def)))||"1".equals(get(key,""));}
    public static Settings env(Role role){
        int dPort=switch(role){case ONLINE->4331;case SEARCH->4332;case CRAWL_CONTROL->4333;case CRAWL_EXECUTOR->4334;case DATA_EXECUTOR->4335;case GATEWAY->4320;};
        boolean cloud="cloud".equalsIgnoreCase(get("ASAP_MODE","local"));
        var s=new Settings(role,Path.of(get("ASAP_DATA_DIR",".runtime")),Path.of(get("ASAP_SITE_DIR","web/dist")),
            Path.of(get("ASAP_CONTRACT","contract/openapi.json")),cloud,on("ASAP_SEED",!cloud),on("ASAP_DB_MIGRATE",!cloud),
            get("ASAP_BIND",cloud?"0.0.0.0":"127.0.0.1"),Integer.parseInt(get("ASAP_PORT",Integer.toString(dPort))),
            get("ASAP_DB_URL",""),get("ASAP_DB_USER",""),get("ASAP_DB_PASSWORD",""),get("ASAP_CSS_URL",""),
            get("ASAP_CSS_INDEX","asap-achievements-v1"),get("ASAP_CSS_USER",""),get("ASAP_CSS_PASSWORD",""),
            get("ASAP_BLOB_MODE",cloud?"obs":"file"),get("ASAP_OBS_ENDPOINT",""),get("ASAP_OBS_BUCKET",""),
            get("ASAP_OBS_ACCESS_KEY",""),get("ASAP_OBS_SECRET_KEY",""),get("ASAP_JWT_PRIVATE_FILE",""),
            get("ASAP_JWT_PUBLIC_FILE",""),on("ASAP_ONCE",false),get("ASAP_JOB_ID",""),
            get("ASAP_ORIGIN","http://127.0.0.1:4320"),on("ASAP_ENABLE_LIVE_SOURCES",false));
        if(cloud&&role!=Role.GATEWAY){
            if(s.seed)throw new IllegalArgumentException("Do not seed test credentials in cloud mode");
            if(s.jdbc.isBlank()||s.verifyKey.isBlank()||(role==Role.ONLINE&&s.signingKey.isBlank()))
                throw new IllegalArgumentException("Cloud mode requires RDS settings and JWT key files.");
            if((role==Role.SEARCH||role==Role.DATA_EXECUTOR)&&s.css.isBlank())throw new IllegalArgumentException("Cloud mode requires CSS.");
            if((role==Role.ONLINE||role==Role.CRAWL_CONTROL||role==Role.CRAWL_EXECUTOR||role==Role.DATA_EXECUTOR)
                &&(!s.blobMode.equals("obs")||s.obsEndpoint.isBlank()||s.obsBucket.isBlank()))
                throw new IllegalArgumentException("Cloud mode requires a private OBS bucket.");
        }
        return s;
    }
    public static Role role(String value){return Role.valueOf(value.replace('-','_').toUpperCase(Locale.ROOT));}
}
