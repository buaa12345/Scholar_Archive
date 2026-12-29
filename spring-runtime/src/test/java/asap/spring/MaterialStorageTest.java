package asap.spring;

import asap.*;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class MaterialStorageTest {
    @TempDir Path dir;

    @Test void oldAndNewKeysRemainReadableWhenWritesRollBack(){
        var files=new ObjectsStore.Local(dir.resolve("disk"));
        var remote=new ObjectsStore.Local(dir.resolve("private-bucket"));
        var write=new ObjectsStore.Materials(files,remote,true);
        var rollback=new ObjectsStore.Materials(files,remote,false);
        String old=files.materialKey("M1"),newKey=write.materialKey("M2");
        files.put(old,new byte[]{1},"image/png");
        write.put(newKey,new byte[]{2},"image/png");
        write.put("imports/sample/original",new byte[]{3},"application/octet-stream");
        assertEquals("obs/materials/M2",newKey);
        assertEquals("materials/M3",rollback.materialKey("M3"));
        assertArrayEquals(new byte[]{1},write.get(old));
        assertArrayEquals(new byte[]{2},rollback.get(newKey));
        assertArrayEquals(new byte[]{3},files.get("imports/sample/original"));
        assertThrows(ApiError.class,()->files.get(newKey));
        assertThrows(ApiError.class,()->remote.get("imports/sample/original"));
        assertThrows(ApiError.class,()->write.get("obs/materials/../M2"));
        rollback.delete(newKey);
        assertThrows(ApiError.class,()->remote.get(newKey));
        assertArrayEquals(new byte[]{1},rollback.get(old));
        write.close();
    }

    @Test void misconfigurationDoesNotSilentlyChangeStorage(){
        var settings=new Settings(Settings.Role.ONLINE,dir,dir,dir,false,false,false,"127.0.0.1",0,
            "","","","","","","","file","","","","","","",false,"","",false);
        assertInstanceOf(ObjectsStore.Local.class,ObsObjects.open(settings,"off"));
        assertThrows(IllegalArgumentException.class,()->ObsObjects.open(settings,"on"));
        assertThrows(IllegalArgumentException.class,()->ObsObjects.open(settings,"write"));
        assertThrows(IllegalArgumentException.class,()->ObsObjects.open(settings,"read"));
    }
}
