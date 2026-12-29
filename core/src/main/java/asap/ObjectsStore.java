package asap;

import java.nio.file.*;
import java.io.IOException;

public interface ObjectsStore extends AutoCloseable {
    default String materialKey(String id){return "materials/"+id;}
    void put(String key,byte[] content,String media);
    byte[] get(String key);
    default void delete(String key){}
    @Override default void close(){}
    static ObjectsStore local(Settings s){
        if(!s.blobMode().equals("file"))throw new IllegalArgumentException("OBS requires the Spring Boot artifact");
        return new Local(s.data().resolve("objects"));
    }
    static void validate(String key){
        if(key==null||!key.matches("[a-zA-Z0-9][a-zA-Z0-9_/-]{0,179}")||key.contains("//")||key.endsWith("/"))
            throw ApiError.field("key","Invalid object key.");
    }
    /** Single-host cutover. Persist the route with every new material, including during rollback. */
    record Materials(ObjectsStore files,ObjectsStore obs,boolean writeToObs) implements ObjectsStore {
        private static final String PREFIX="obs/materials/";
        @Override public String materialKey(String id){return writeToObs?PREFIX+id:files.materialKey(id);}
        private ObjectsStore route(String key){
            validate(key);
            return key.startsWith(PREFIX)?obs:files;
        }
        @Override public void put(String key,byte[] content,String media){route(key).put(key,content,media);}
        @Override public byte[] get(String key){return route(key).get(key);}
        @Override public void delete(String key){route(key).delete(key);}
        @Override public void close(){try{obs.close();}finally{files.close();}}
    }
    record Local(Path dir) implements ObjectsStore {
        @Override public void put(String key,byte[] content,String media){
            validate(key);Path p=dir.resolve(key);
            try{Files.createDirectories(p.getParent());Files.write(p,content);}catch(IOException e){throw ApiError.unavailable();}
        }
        @Override public byte[] get(String key){
            validate(key);try{return Files.readAllBytes(dir.resolve(key));}
            catch(NoSuchFileException e){throw ApiError.missing();}catch(IOException e){throw ApiError.unavailable();}
        }
        @Override public void delete(String key){
            validate(key);try{Files.deleteIfExists(dir.resolve(key));}
            catch(IOException e){throw ApiError.unavailable();}
        }
    }
}
