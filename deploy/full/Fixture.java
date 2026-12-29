package asap;
import java.nio.file.*;
import java.util.*;
import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.index.*;
import org.apache.lucene.store.*;
import static asap.Json.*;

/** Local, generated data only. Never run the snapshot builder for tests. */
public class Fixture {
    public static void main(String[] args)throws Exception{
        Path path=Files.createTempDirectory(Path.of("."),"offline-");
        try(var dir=FSDirectory.open(path);var out=new IndexWriter(dir,new IndexWriterConfig(new StandardAnalyzer()))){
            for(int i=1;i<=32;i++){
                String key="A-"+i;
                D r=d("title",i%2==0?"SQL databases and neural networks":"视觉检索 systems","type","PAPER","year",2020+i%6,
                     "visibility","PUBLIC","isSimulated",false,"achievementId",key,"updatedAt","2026-01-01","_private","no",
                     "authors",List.of(d("name","Test Person","email","hidden")),"source",d("name",i%2==0?"A":"B"),"abstractText","Example text",
                     "fields",List.of(d("fieldId","F1","name","Engineering")),"institutions",i%2==0?List.of(d("institutionId","IX","name","College")):List.of(),
                     "paper",d("citationCount",i,"doi","10.1000/test"+i));
                Build.add(out,key,r);
                for(D hidden:List.of(r.with("visibility","PRIVATE"),r.with("isSimulated",true),r.with("isPublic",false))){
                    try{Build.add(out,key,hidden);throw new AssertionError("private record");}catch(java.io.IOException expected){}
                }
            }
            out.setLiveCommitData(Map.of("snapshot","2026-01-01 10:00:00","count","32","ready","yes","built",time()).entrySet());
        }
        new Snapshot(32,528,"2026-01-01 10:00:00").save(path.resolveSibling(path.getFileName()+".json"));
        System.out.println(path);
    }
}
