package asap.launch;
import asap.Settings.Role;
import asap.spring.AsapApplication;
public final class CrawlExecutor {
    public static void main(String[] args)throws InterruptedException{AsapApplication.launch(Role.CRAWL_EXECUTOR,args);}
}
