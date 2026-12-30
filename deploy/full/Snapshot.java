package asap;

import java.io.*;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.util.*;
import static asap.Json.*;

/** Independently counted source totals, paired with one published Lucene commit. */
record Snapshot(int records,long citations,String asOf,Map<String,Long> byType) {
    Snapshot(int records,long citations,String asOf){this(records,citations,asOf,Map.of());}
    Snapshot {
        if(records<=0||citations<0||asOf==null||!asOf.matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}"))
            throw new IllegalArgumentException("Invalid snapshot totals or timestamp");
        LocalDateTime.parse(asOf.replace(' ','T'));
        byType=Map.copyOf(byType);
        if(!byType.isEmpty()&&(!byType.keySet().equals(Set.copyOf(Build.KINDS))||
            byType.values().stream().anyMatch(n->n<0||n>records)||
            byType.values().stream().mapToLong(Long::longValue).sum()!=records))
            throw new IllegalArgumentException("Inconsistent source breakdown");
    }
    static Snapshot load(Path manifest)throws IOException{
        D doc=read(Files.readAllBytes(manifest));
        if(!(doc.get("records") instanceof Integer)
            ||!(doc.get("citations") instanceof Integer||doc.get("citations") instanceof Long))
            throw new IOException("Missing integer snapshot totals");
        Map<String,Long> counts=new LinkedHashMap<>();
        if(doc.containsKey("byType")){
            D raw=doc.o("byType");
            if(raw.size()!=Build.KINDS.size())throw new IOException("Missing source breakdown");
            for(String k:Build.KINDS){
                if(!(raw.get(k) instanceof Integer))throw new IOException("Invalid type count");
                counts.put(k,raw.n(k));
            }
        }
        return new Snapshot(Math.toIntExact(doc.n("records")),doc.n("citations"),doc.s("asOf"),counts);
    }
    void save(Path manifest)throws IOException{
        D result=d("records",records,"citations",citations,"asOf",asOf);
        if(!byType.isEmpty())result.put("byType",byType);
        Files.write(manifest,bytes(result),StandardOpenOption.CREATE_NEW);
    }
    void verifyTypes(long[] counts)throws IOException{
        if(byType.isEmpty())return;
        for(int i=0;i<Build.KINDS.size();i++)
            if(byType.get(Build.KINDS.get(i))!=counts[i])throw new IOException("Source count differs for "+Build.KINDS.get(i));
    }
    void verify(int count,long refs,String timestamp)throws IOException{
        if(count!=records||refs!=citations||!asOf.equals(timestamp))throw new IOException("Source and index snapshot differ");
    }
}
