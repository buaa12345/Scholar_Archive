package asap.spring;

import asap.*;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import java.util.Map;
import java.util.concurrent.*;
import org.flywaydb.core.Flyway;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.*;
import org.springframework.boot.autoconfigure.*;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.*;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import java.nio.charset.StandardCharsets;

@SpringBootConfiguration
@EnableAutoConfiguration
@Import(RestApi.class)
public class AsapApplication {
    public static void launch(Settings.Role role,String[] args)throws InterruptedException{
        Settings settings=Settings.env(role);
        boolean worker=role==Settings.Role.CRAWL_EXECUTOR||role==Settings.Role.DATA_EXECUTOR;
        if(settings.migrate()&&!settings.jdbc().isBlank()){
            Flyway.configure().dataSource(settings.jdbc(),settings.dbUser(),settings.dbPassword()).locations("classpath:db/migration").load().migrate();
        }
        if("true".equalsIgnoreCase(System.getenv("ASAP_MIGRATE_ONLY"))){
            if(!settings.migrate()||settings.jdbc().isBlank())throw new IllegalArgumentException("Schema init requires RDS/MySQL migration mode.");
            Store.open(settings); // Resume and finish catalog backfill before deploying service replicas.
            return;
        }
        try(var context=new SpringApplicationBuilder(AsapApplication.class).web(worker&&settings.once()?WebApplicationType.NONE:WebApplicationType.SERVLET)
            .initializers(c->c.getBeanFactory().registerSingleton("asapSettings",settings))
            .properties(Map.of("server.address",settings.bind(),"server.port",Integer.toString(settings.port()),"spring.servlet.multipart.enabled","false",
                "server.error.include-stacktrace","never","management.endpoints.web.exposure.include","health")).run(args)){
            Api api=context.getBean(Api.class);
            if(worker&&settings.once()){
                long deadline=System.currentTimeMillis()+180_000;
                if(settings.jobId().isBlank())throw new IllegalArgumentException("A one-shot worker requires ASAP_JOB_ID");
                if(settings.jobId().equals("outbox")){api.worker.data();return;}
                while(System.currentTimeMillis()<deadline){
                    if(api.worker.done())return;
                    if(role==Settings.Role.CRAWL_EXECUTOR)api.worker.crawl();else api.worker.data();
                    Thread.sleep(400);
                }
                throw new IllegalStateException("Worker did not finish before its lease window");
            }
            ScheduledExecutorService poll=Executors.newScheduledThreadPool(2);
            var stopped=new CountDownLatch(1);
            // Stop periodic work before Spring destroys the API and its database pool.
            context.addApplicationListener(event->{
                if(!(event instanceof ContextClosedEvent closed)||closed.getApplicationContext()!=context)return;
                poll.shutdown();
                try{
                    if(!poll.awaitTermination(5,TimeUnit.SECONDS))poll.shutdownNow();
                }catch(InterruptedException e){
                    poll.shutdownNow();
                    Thread.currentThread().interrupt();
                }finally{stopped.countDown();}
            });
            try{
                if(worker)poll.scheduleWithFixedDelay(()->{
                    try{if(role==Settings.Role.CRAWL_EXECUTOR)api.worker.crawl();else api.worker.data();}
                    catch(RuntimeException e){System.err.println("Worker iteration failed: "+e.getClass().getSimpleName());}
                },100,500,TimeUnit.MILLISECONDS);
                if(role==Settings.Role.ONLINE)poll.scheduleWithFixedDelay(api::refreshStatistics,500,5000,TimeUnit.MILLISECONDS);
                if(role==Settings.Role.CRAWL_CONTROL){
                    if("cce".equals(System.getenv("ASAP_RUNNER"))){
                        CceJobs jobs=new CceJobs(api);
                        poll.scheduleWithFixedDelay(jobs::tick,200,2000,TimeUnit.MILLISECONDS);
                    }
                    poll.scheduleWithFixedDelay(api::runScheduledHarvest,10_000,60_000,TimeUnit.MILLISECONDS);
                }
                String maintFlag=System.getenv("ASAP_DAILY_MAINTENANCE_ENABLED");
                boolean maintenanceOn=maintFlag==null?settings.cloud():("true".equalsIgnoreCase(maintFlag)||"1".equals(maintFlag));
                if((role==Settings.Role.ONLINE||role==Settings.Role.DATA_EXECUTOR)&&maintenanceOn){
                    poll.scheduleWithFixedDelay(api::runDailyMaintenance,30_000,3_600_000,TimeUnit.MILLISECONDS);
                }
                stopped.await();
            }finally{poll.shutdownNow();}
        }
    }

    @Bean(destroyMethod="close")
    @ConditionalOnProperty(name="asap.db.url")
    HikariDataSource database(Settings settings){
        var pool=new HikariDataSource();
        pool.setJdbcUrl(settings.jdbc());
        pool.setUsername(settings.dbUser());
        pool.setPassword(settings.dbPassword());
        pool.setMinimumIdle(1);
        pool.setMaximumPoolSize(Integer.parseInt(System.getenv().getOrDefault("ASAP_DB_POOL_SIZE","12")));
        pool.setConnectionTimeout(5000);
        pool.setValidationTimeout(2000);
        pool.addDataSourceProperty("cachePrepStmts","true");
        pool.addDataSourceProperty("prepStmtCacheSize","128");
        pool.addDataSourceProperty("useLocalSessionState","true");
        return pool;
    }
    @Bean Api mainApi(Settings settings,ObjectProvider<JavaMailSender> mailProvider,ObjectProvider<HikariDataSource> database){
        var encoder=new BCryptPasswordEncoder(12);
        Auth.Passwords passwords=new Auth.Passwords(){
            public String hash(String raw){return "bcrypt-sha256$"+encoder.encode(Json.sha(raw));}
            public boolean verifies(String raw,String encoded){return encoded!=null&&encoded.startsWith("bcrypt-sha256$")?
                encoder.matches(Json.sha(raw),encoded.substring("bcrypt-sha256$".length())):Auth.PORTABLE.verifies(raw,encoded);}
        };
        Evidence.Mail mail=settings.role()==Settings.Role.ONLINE?smtp(mailProvider.getIfAvailable(),System.getenv("ASAP_MAIL_FROM")):null;
        ObjectsStore objects=settings.blobMode().equals("obs")&&settings.role()!=Settings.Role.SEARCH?
            new ObsObjects(settings):new ObjectsStore.Local(settings.data().resolve("objects"));
        return new Api(settings,objects,passwords,mail,settings.jdbc().isBlank()?null:database.getObject());
    }
    static Evidence.Mail smtp(JavaMailSender sender,String from){
        if(sender==null)return null;
        if(from==null||from.isBlank()||from.contains("\r")||from.contains("\n"))
            throw new IllegalStateException("Set ASAP_MAIL_FROM for the online SMTP service");
        return (id,to,code)->{
            var message=new SimpleMailMessage();message.setFrom(from);message.setTo(to);message.setSubject("Scholar Archive verification");
            message.setText("Your Scholar Archive verification code is "+code+". It expires in 10 minutes.");
            try{sender.send(message);}catch(org.springframework.mail.MailException e){throw ApiError.unavailable();}
        };
    }
}
