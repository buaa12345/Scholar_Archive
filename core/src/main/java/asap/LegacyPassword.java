package asap;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.concurrent.Semaphore;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Verifies only the old demo's fixed scrypt format, until login upgrades the hash.
 * RFC 7914 (https://www.rfc-editor.org/rfc/rfc7914), N=16384, r=8, p=1.
 */
final class LegacyPassword {
    private static final Pattern ENCODED=Pattern.compile("scrypt\\$([A-Za-z0-9_-]{24})\\$([a-f0-9]{128})");
    private static final int N=16384,R=8,WORDS=32*R;
    // ROMix takes 16 MiB per check. Bound concurrent checks independently of IP/account throttling.
    private static final Semaphore SLOTS=new Semaphore(2);

    static boolean verifies(String raw,String encoded){
        var fields=ENCODED.matcher(encoded);
        if(!fields.matches()||raw.isEmpty())return false;
        if(!SLOTS.tryAcquire())throw ApiError.retry(42901,"Please wait before signing in again.",1);
        byte[] rawBytes=raw.getBytes(StandardCharsets.UTF_8),check=null;
        try{
            // Node passed the base64url salt as a string, not its decoded bytes.
            check=derive(rawBytes,fields.group(1).getBytes(StandardCharsets.US_ASCII));
            return MessageDigest.isEqual(check,HexFormat.of().parseHex(fields.group(2)));
        }catch(GeneralSecurityException e){throw new IllegalStateException("Cannot verify a legacy password",e);}
        finally{Arrays.fill(rawBytes,(byte)0);if(check!=null)Arrays.fill(check,(byte)0);SLOTS.release();}
    }

    private static byte[] pbkdf2Once(Mac mac,byte[] salt,int size){
        var out=new byte[size];
        byte[] counter=new byte[4];
        for(int i=1,pos=0;pos<size;i++,pos+=32){
            ByteBuffer.wrap(counter).putInt(i);
            mac.update(salt);
            byte[] block=mac.doFinal(counter);
            System.arraycopy(block,0,out,pos,Math.min(32,size-pos));
            Arrays.fill(block,(byte)0);
        }
        return out;
    }

    private static byte[] derive(byte[] password,byte[] salt)throws GeneralSecurityException{
        Mac h=Mac.getInstance("HmacSHA256");
        h.init(new SecretKeySpec(password,"HmacSHA256"));
        byte[] b=pbkdf2Once(h,salt,128*R);
        int[] x=new int[WORDS],y=new int[WORDS],scratch=new int[16],round=new int[16],memory=new int[N*WORDS];
        var buffer=ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
        try{
            buffer.get(x);
            for(int i=0;i<N;i++){
                System.arraycopy(x,0,memory,i*WORDS,WORDS);
                blockMix(x,y,scratch,round);
                int[] swap=x;x=y;y=swap;
            }
            for(int i=0;i<N;i++){
                int offset=(x[WORDS-16]&(N-1))*WORDS;
                for(int j=0;j<WORDS;j++)x[j]^=memory[offset+j];
                blockMix(x,y,scratch,round);
                int[] swap=x;x=y;y=swap;
            }
            buffer.rewind();buffer.put(x);
            return pbkdf2Once(h,b,64);
        }finally{
            Arrays.fill(b,(byte)0);
            for(int[] values:new int[][]{x,y,scratch,round,memory})Arrays.fill(values,0);
        }
    }

    private static void blockMix(int[] in,int[] out,int[] x,int[] t){
        System.arraycopy(in,WORDS-16,x,0,16);
        for(int i=0;i<2*R;i++){
            for(int j=0;j<16;j++)x[j]^=in[16*i+j];
            System.arraycopy(x,0,t,0,16);
            for(int j=0;j<4;j++){
                quarter(t,0,4,8,12);quarter(t,5,9,13,1);quarter(t,10,14,2,6);quarter(t,15,3,7,11);
                quarter(t,0,1,2,3);quarter(t,5,6,7,4);quarter(t,10,11,8,9);quarter(t,15,12,13,14);
            }
            for(int j=0;j<16;j++)x[j]+=t[j];
            System.arraycopy(x,0,out,16*(i/2+(i%2)*R),16);
        }
    }

    private static void quarter(int[] x,int a,int b,int c,int d){
        x[b]^=Integer.rotateLeft(x[a]+x[d],7);
        x[c]^=Integer.rotateLeft(x[b]+x[a],9);
        x[d]^=Integer.rotateLeft(x[c]+x[b],13);
        x[a]^=Integer.rotateLeft(x[d]+x[c],18);
    }

    private LegacyPassword(){}
}
