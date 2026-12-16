package asap;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.function.Supplier;
import static asap.Json.*;

public interface Store {
    <T>T tx(Supplier<T> action);
    D find(String bucket,String id);
    List<D> all(String bucket);
    void save(String bucket,String id,D doc);
    void delete(String bucket,String id);
    default D require(String bucket,String id){D v=find(bucket,id);if(v==null)throw ApiError.missing();return v;}
    static Store open(Settings s){return s.jdbc().isBlank()?new Filesystem(s.data().resolve("store")):new Sql(s);}

    final class Filesystem implements Store {
        private final Path dir, state, locks;
        private final ThreadLocal<D> current=new ThreadLocal<>();
        private final Object monitor=new Object();
        public Filesystem(Path dir){this.dir=dir;state=dir.resolve("state.json");locks=dir.resolve("state.lck");}
        private <T>T read(boolean persistent,Supplier<T> action){
            if(current.get()!=null)return action.get();
            synchronized(monitor){
                try{
                    Files.createDirectories(dir);
                    try(var file=FileChannel.open(locks,StandardOpenOption.CREATE,StandardOpenOption.WRITE);var lock=file.lock()){
                        current.set(Files.exists(state)?Json.read(Files.readAllBytes(state)):d());
                        try{
                            T result=action.get();
                            if(persistent){
                                Path tmp=dir.resolve("snapshot-"+UUID.randomUUID()+".tmp");
                                try{
                                    Files.write(tmp,Json.bytes(current.get()),StandardOpenOption.CREATE_NEW);
                                    try{Files.move(tmp,state,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);}
                                    catch(AtomicMoveNotSupportedException e){Files.move(tmp,state,StandardCopyOption.REPLACE_EXISTING);}
                                } finally{Files.deleteIfExists(tmp);}
                            }
                            return result;
                        }finally{current.remove();}
                    }
                }catch(IOException e){throw ApiError.unavailable();}
            }
        }
        @Override public <T>T tx(Supplier<T> action){return read(true,action);}
        private D bucket(String b){Object v=current.get().get(b);if(v instanceof D r)return r;D m=obj(v);current.get().put(b,m);return m;}
        @Override public D find(String b,String i){return read(false,()->{Object v=bucket(b).get(i);return v==null?null:new D(obj(v));});}
        @Override public List<D> all(String b){return read(false,()->bucket(b).values().stream().map(Json::obj).map(D::new).toList());}
        @Override public void save(String b,String i,D doc){tx(()->{bucket(b).put(i,new D(doc));return null;});}
        @Override public void delete(String b,String i){tx(()->{bucket(b).remove(i);return null;});}
    }
    final class Sql implements Store {
        private final Settings settings;
        private final ThreadLocal<Connection> active=new ThreadLocal<>();
        public Sql(Settings settings){
            this.settings=settings;
            if(settings.migrate()){
                try(var conn=connect();var s=conn.createStatement()){
                    s.execute("CREATE TABLE IF NOT EXISTS asap_document (bucket VARCHAR(40) NOT NULL, id VARCHAR(180) NOT NULL, payload JSON NOT NULL, PRIMARY KEY(bucket,id)) ENGINE=InnoDB");
                    s.execute("CREATE TABLE IF NOT EXISTS asap_transaction_lock (id INT PRIMARY KEY) ENGINE=InnoDB");
                    s.execute("INSERT IGNORE INTO asap_transaction_lock(id) VALUES (1)");
                }catch(SQLException e){throw new IllegalStateException("RDS/MySQL schema initialization failed (SQL state "+e.getSQLState()+")",e);}
            }
            try(var conn=connect();var s=conn.createStatement();var r=s.executeQuery("SELECT id FROM asap_transaction_lock WHERE id=1")){if(!r.next())throw new IllegalStateException("Missing transaction lock row");}
            catch(SQLException e){throw new IllegalStateException("RDS/MySQL unavailable or schema not initialized (SQL state "+e.getSQLState()+")",e);}
        }
        private Connection connect() throws SQLException{return DriverManager.getConnection(settings.jdbc(),settings.dbUser(),settings.dbPassword());}
        @Override public <T>T tx(Supplier<T> action){
            if(active.get()!=null)return action.get();
            try(var c=connect()){
                c.setAutoCommit(false);active.set(c);
                try{
                    try(var s=c.createStatement();var r=s.executeQuery("SELECT id FROM asap_transaction_lock WHERE id=1 FOR UPDATE")){if(!r.next())throw ApiError.unavailable();}
                    T result=action.get();c.commit();return result;
                }catch(RuntimeException|SQLException e){c.rollback();throw e;}
                finally{active.remove();}
            }catch(SQLException e){throw ApiError.unavailable();}
        }
        private interface Query<T>{T run(Connection c)throws SQLException;}
        private <T>T query(Query<T> fn){try{if(active.get()!=null)return fn.run(active.get());try(var c=connect()){return fn.run(c);}}
            catch(SQLException ex){throw ApiError.unavailable();}}
        @Override public D find(String b,String id){return query(c->{try(var p=c.prepareStatement("SELECT payload FROM asap_document WHERE bucket=? AND id=?")){
            p.setString(1,b);p.setString(2,id);try(var r=p.executeQuery()){return r.next()?Json.read(r.getBytes(1)):null;}
        }});}
        @Override public List<D> all(String b){return query(c->{try(var p=c.prepareStatement("SELECT payload FROM asap_document WHERE bucket=? ORDER BY id")){
            p.setString(1,b);var out=new ArrayList<D>();try(var r=p.executeQuery()){while(r.next())out.add(Json.read(r.getBytes(1)));}return out;
        }});}
        @Override public void save(String b,String i,D doc){tx(()->query(c->{try(var p=c.prepareStatement(
                "INSERT INTO asap_document(bucket,id,payload) VALUES (?,?,?) ON DUPLICATE KEY UPDATE payload=VALUES(payload)")){
            p.setString(1,b);p.setString(2,i);p.setString(3,Json.stringify(doc));p.executeUpdate();return null;
        }}));}
        @Override public void delete(String b,String i){tx(()->query(c->{try(var p=c.prepareStatement("DELETE FROM asap_document WHERE bucket=? AND id=?")){
            p.setString(1,b);p.setString(2,i);p.executeUpdate();return null;
        }}));}
    }
}
