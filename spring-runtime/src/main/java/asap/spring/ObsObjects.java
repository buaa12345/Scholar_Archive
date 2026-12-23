package asap.spring;

import asap.*;
import com.obs.services.ObsClient;
import com.obs.services.exception.ObsException;
import com.obs.services.model.ObjectMetadata;
import com.obs.services.model.PutObjectRequest;
import java.io.*;
import java.net.URI;

final class ObsObjects implements ObjectsStore {
    private final ObsClient client;
    private final String bucket;
    ObsObjects(Settings s){
        URI endpoint=URI.create(s.obsEndpoint());
        if(!"https".equals(endpoint.getScheme())||endpoint.getHost()==null||endpoint.getUserInfo()!=null
            ||s.obsAccess().isBlank()||s.obsSecret().isBlank())throw new IllegalArgumentException("Private OBS access requires an HTTPS endpoint and credentials.");
        client=new ObsClient(s.obsAccess(),s.obsSecret(),s.obsEndpoint());
        bucket=s.obsBucket();
    }
    @Override public void put(String key,byte[] data,String media){
        ObjectsStore.validate(key);
        try(var in=new ByteArrayInputStream(data)){
            var metadata=new ObjectMetadata();metadata.setContentLength((long)data.length);metadata.setContentType(media);
            var req=new PutObjectRequest(bucket,key,in);req.setMetadata(metadata);
            client.putObject(req);
        }catch(IOException|ObsException e){throw ApiError.unavailable();}
    }
    @Override public byte[] get(String key){
        ObjectsStore.validate(key);
        try(var in=client.getObject(bucket,key).getObjectContent()){
            byte[] data=in.readNBytes(10*1024*1024+1);
            if(data.length>10*1024*1024)throw ApiError.of(41301,"Object exceeds the application limit.");
            return data;
        }catch(IOException e){throw ApiError.unavailable();}
        catch(ObsException e){if(e.getResponseCode()==404)throw ApiError.missing();throw ApiError.unavailable();}
    }
    @Override public void delete(String key){
        ObjectsStore.validate(key);
        try{client.deleteObject(bucket,key);}
        catch(ObsException e){if(e.getResponseCode()!=404)throw ApiError.unavailable();}
    }
    @Override public void close(){try{client.close();}catch(Exception ignored){}}
}
