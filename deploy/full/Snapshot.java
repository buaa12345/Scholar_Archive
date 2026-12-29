package asap;

import java.io.*;
import java.nio.file.*;
import java.time.LocalDateTime;
import static asap.Json.*;

/** Independently counted source totals, paired with one published Lucene commit. */
record Snapshot(int records,long citations,String asOf) {
    Snapshot {
        if(records<=0||citations<0||asOf==null||!asOf.matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}"))
            throw new IllegalArgumentException("Invalid snapshot totals or timestamp");
        LocalDateTime.parse(asOf.replace(' ','T'));
    }
    static Snapshot load(Path manifest)throws IOException{
        D doc=read(Files.readAllBytes(manifest));
        if(!(doc.get("records") instanceof Integer)
            ||!(doc.get("citations") instanceof Integer||doc.get("citations") instanceof Long))
            throw new IOException("Missing integer snapshot totals");
        return new Snapshot(Math.toIntExact(doc.n("records")),doc.n("citations"),doc.s("asOf"));
    }
    void save(Path manifest)throws IOException{
        Files.write(manifest,bytes(d("records",records,"citations",citations,"asOf",asOf)),StandardOpenOption.CREATE_NEW);
    }
    void verify(int count,long refs,String timestamp)throws IOException{
        if(count!=records||refs!=citations||!asOf.equals(timestamp))throw new IOException("Source and index snapshot differ");
    }
}
