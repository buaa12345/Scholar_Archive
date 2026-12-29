package asap;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.function.Function;
import java.util.function.Supplier;
import static asap.Json.*;

public interface Store {
    record Entry(String id,D value){}
    enum Scope { CATALOG, IDENTITY, QUOTA, STATISTICS }
    <T>T tx(Supplier<T> action);
    default <T>T tx(Scope scope,Supplier<T> action){return tx(action);}
    default Iterable<D> scan(String bucket){
        return ()->new Iterator<>(){
            private Iterator<Entry> page=Collections.emptyIterator();
            private String cursor="";
            private boolean done=false;
            public boolean hasNext(){
                if(!page.hasNext()&&!done){
                    var batch=after(bucket,cursor,500);
                    done=batch.size()<500;
                    page=batch.iterator();
                }
                return page.hasNext();
            }
            public D next(){
                if(!hasNext())throw new NoSuchElementException();
                Entry item=page.next();cursor=item.id();return item.value();
            }
        };
    }
    default List<D> due(long now,int limit){
        return all("indexEvents").stream().filter(x->x.n("next")<=now).limit(limit).toList();
    }
    default Map<String,D> findMany(String bucket,Collection<String> ids){
        Map<String,D> rows=new HashMap<>();
        for(String id:ids){
            D found=find(bucket,id);
            if(found!=null)rows.put(id,found);
        }
        return rows;
    }
    default String taxonomy(){return Analytics.taxonomyVersion(all("fields"));}
    // OA-I is reserved for source-specific institutions. Do not use a name match to
    // collapse two externally distinct institutions or scan them on each import.
    default List<D> localInstitutions(){
        return all("institutions").stream().filter(i->!i.s("institutionId").startsWith("OA-I")).toList();
    }
    default List<D> scholarsBy(String value,boolean orcid,boolean visibleOnly){
        return all("scholars").stream().filter(s->!visibleOnly||Records.visible(s))
            .filter(s->orcid?Evidence.canonicalOrcid(s.s("orcid")).equals(value):
                Governance.compare(s.s("name")).equals(value)||SqlCatalog.shortName(s).equals(value))
            .limit(orcid?2:20).toList();
    }
    default D portalFor(String id){
        return all("portals").stream().filter(x->x.s("scholarId").equals(id)).findFirst().orElse(null);
    }
    default List<D> publicationCandidates(D row){
        String strong=Governance.strong(row);
        var candidates=new ArrayList<D>();
        for(D r:scan("achievements")){
            if(!r.s("type").equals(row.s("type"))||Governance.simulated(r)!=Governance.simulated(row))continue;
            if(!strong.isBlank()&&strong.equals(Governance.strong(r))||
                Records.year(r)==Records.year(row)&&lower(r.s("title")).equals(lower(row.s("title"))))
                candidates.add(r);
        }
        return candidates;
    }
    <T>T readSnapshot(Supplier<T> action);
    D find(String bucket,String id);
    List<D> all(String bucket);
    default List<D> project(String bucket,Function<D,D> projection){
        return all(bucket).stream().map(projection).filter(Objects::nonNull).toList();
    }
    default List<D> possibleAuthorRecords(String scholarId,List<String> aliases){return all("achievements");}
    List<Entry> after(String bucket,String cursor,int limit);
    void save(String bucket,String id,D doc);
    void delete(String bucket,String id);
    default D require(String bucket,String id){D v=find(bucket,id);if(v==null)throw ApiError.missing();return v;}
    private static boolean affectsAnalytics(String bucket){
        return Set.of("achievements","scholars","fields","institutions").contains(bucket);
    }
    private static D analyticsRevision(){return d("revision",UUID.randomUUID().toString());}
    private static D indexRevision(){return analyticsRevision().with("updated",time());}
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
        @Override public <T>T readSnapshot(Supplier<T> action){return read(false,action);}
        private D bucket(String b){Object v=current.get().get(b);if(v instanceof D r)return r;D m=obj(v);current.get().put(b,m);return m;}
        @Override public D find(String b,String i){return read(false,()->{Object v=bucket(b).get(i);return v==null?null:new D(obj(v));});}
        @Override public List<D> all(String b){return read(false,()->bucket(b).values().stream().map(Json::obj).map(D::new).toList());}
        @Override public List<D> due(long now,int limit){
            return read(false,()->bucket("indexEvents").values().stream().map(Json::obj)
                .filter(x->x.n("next")<=now).limit(limit).map(D::new).toList());
        }
        @Override public List<Entry> after(String b,String cursor,int limit){return read(false,()->bucket(b).entrySet().stream()
            .filter(e->e.getKey().compareTo(cursor)>0).sorted(Map.Entry.comparingByKey()).limit(limit)
            .map(e->new Entry(e.getKey(),new D(obj(e.getValue())))).toList());}
        @Override public void save(String b,String i,D doc){tx(()->{
            bucket(b).put(i,new D(doc));
            if(b.equals("searchIndex"))bucket("meta").put("index",indexRevision());
            if(affectsAnalytics(b))bucket("meta").put("analytics",analyticsRevision());
            return null;
        });}
        @Override public void delete(String b,String i){tx(()->{
            if(bucket(b).remove(i)!=null){
                if(affectsAnalytics(b))bucket("meta").put("analytics",analyticsRevision());
                if(b.equals("searchIndex"))bucket("meta").put("index",indexRevision());
            }
            return null;
        });}
    }
    final class Sql implements Store {
        private final Settings settings;
        private final ThreadLocal<Connection> active=new ThreadLocal<>();
        private final ThreadLocal<String> taxonomyVersion=new ThreadLocal<>();
        @Override public String taxonomy(){
            String current=taxonomyVersion.get();
            if(current==null){
                current=Store.super.taxonomy();
                if(active.get()!=null)taxonomyVersion.set(current);
            }
            return current;
        }
        private final ThreadLocal<Boolean> analyticsChanged=new ThreadLocal<>();
        private final ThreadLocal<Boolean> indexChanged=new ThreadLocal<>();
        public Sql(Settings settings){this(settings,true);}
        private final javax.sql.DataSource source;
        Sql(Settings settings,boolean backfill){this(settings,backfill,null);}
        Sql(Settings settings,boolean backfill,javax.sql.DataSource source){
            this.settings=settings;
            this.source=source;
            if(settings.migrate()){
                try(var conn=connect();var s=conn.createStatement()){
                    s.execute("CREATE TABLE IF NOT EXISTS asap_document (bucket VARCHAR(40) NOT NULL, id VARCHAR(180) NOT NULL, payload JSON NOT NULL, PRIMARY KEY(bucket,id)) ENGINE=InnoDB");
                    s.execute("CREATE TABLE IF NOT EXISTS asap_transaction_lock (id INT PRIMARY KEY) ENGINE=InnoDB");
                    s.execute("INSERT IGNORE INTO asap_transaction_lock(id) VALUES (1)");
                }catch(SQLException e){throw new IllegalStateException("RDS/MySQL schema initialization failed (SQL state "+e.getSQLState()+")",e);}
            }
            try(var conn=connect()){SqlCatalog.initialize(conn,settings.migrate());}
            catch(SQLException e){throw new IllegalStateException("RDS/MySQL unavailable or schema not initialized (SQL state "+e.getSQLState()+")",e);}
            if(backfill)SqlCatalog.backfill(this);
            else if(!Optional.ofNullable(find("meta","catalog-v4-achievements")).orElseGet(Json::d).b("done"))
                throw new IllegalStateException("Complete V4 backfill before auditing");
        }
        private Connection connect() throws SQLException{
            return source==null?DriverManager.getConnection(settings.jdbc(),settings.dbUser(),settings.dbPassword()):source.getConnection();
        }
        @Override public <T>T tx(Supplier<T> action){return tx(Scope.CATALOG,action);}
        @Override public <T>T tx(Scope scope,Supplier<T> action){
            if(active.get()!=null)return action.get();
            try(var c=connect()){
                c.setAutoCommit(false);active.set(c);
                try{
                    try(var s=c.prepareStatement("SELECT id FROM asap_transaction_lock WHERE id=? FOR UPDATE")){
                        s.setInt(1,scope.ordinal()+1);
                        try(var r=s.executeQuery()){if(!r.next())throw ApiError.unavailable();}
                    }
                    T result=action.get();c.commit();return result;
                }catch(RuntimeException|SQLException e){c.rollback();throw e;}
                finally{active.remove();analyticsChanged.remove();indexChanged.remove();taxonomyVersion.remove();}
            }catch(SQLException e){throw ApiError.unavailable();}
        }
        @Override public <T>T readSnapshot(Supplier<T> action){
            if(active.get()!=null)return action.get();
            try(var c=connect()){
                c.setReadOnly(true);
                c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
                c.setAutoCommit(false);
                active.set(c);
                try{return action.get();}
                finally{active.remove();taxonomyVersion.remove();c.rollback();}
            }catch(SQLException e){throw ApiError.unavailable();}
        }
        private void markChanged(String bucket){
            if(bucket.equals("searchIndex")&&indexChanged.get()==null){
                indexChanged.set(true);
                save("meta","index",indexRevision());
            }
            if(bucket.equals("fields"))taxonomyVersion.remove();
            if(affectsAnalytics(bucket)&&analyticsChanged.get()==null){
                analyticsChanged.set(true);
                save("meta","analytics",analyticsRevision());
            }
        }
        interface Query<T>{T run(Connection c)throws SQLException;}
        <T>T query(Query<T> fn){try{if(active.get()!=null)return fn.run(active.get());try(var c=connect()){return fn.run(c);}}
            catch(SQLException ex){throw ApiError.unavailable();}}
        @Override public D find(String b,String id){return query(c->{try(var p=c.prepareStatement("SELECT payload FROM asap_document WHERE bucket=? AND id=?")){
            p.setString(1,b);p.setString(2,id);try(var r=p.executeQuery()){return r.next()?Json.read(r.getBytes(1)):null;}
        }});}
        @Override public List<D> all(String b){return project(b,Function.identity());}
        void visit(String bucket,java.util.function.ObjIntConsumer<D> visitor){
            query(c->{
                try(var p=c.prepareStatement("SELECT payload FROM asap_document WHERE bucket=? ORDER BY id")){
                    p.setFetchSize(Integer.MIN_VALUE);
                    p.setString(1,bucket);
                    try(var r=p.executeQuery()){
                        while(r.next()){
                            byte[] data=r.getBytes(1);
                            visitor.accept(Json.read(data),data.length);
                        }
                    }
                }
                return null;
            });
        }
        @Override public List<D> project(String b,Function<D,D> projection){
            var out=new ArrayList<D>();
            visit(b,(doc,length)->{
                D row=projection.apply(doc);
                if(row!=null)out.add(row);
            });
            return out;
        }
        @Override public Map<String,D> findMany(String bucket,Collection<String> ids){
            if(ids.isEmpty())return Map.of();
            return query(c->{
                var keys=new ArrayList<>(new LinkedHashSet<>(ids));
                var found=new HashMap<String,D>();
                for(int start=0;start<keys.size();start+=500){
                    var page=keys.subList(start,Math.min(start+500,keys.size()));
                    String slots=String.join(",",Collections.nCopies(page.size(),"?"));
                    try(var p=c.prepareStatement("SELECT id,payload FROM asap_document WHERE bucket=? AND id IN ("+slots+")")){
                        p.setString(1,bucket);
                        for(int i=0;i<page.size();i++)p.setString(i+2,page.get(i));
                        try(var r=p.executeQuery()){while(r.next())found.put(r.getString(1),Json.read(r.getBytes(2)));}
                    }
                }
                return found;
            });
        }
        @Override public List<D> possibleAuthorRecords(String scholarId,List<String> aliases){
            return query(c->SqlCatalog.docs(c,"SELECT d.payload FROM (SELECT DISTINCT work_id FROM asap_work_author WHERE scholar_id=?) a "+
                "JOIN asap_document d ON d.bucket='achievements' AND d.id=a.work_id ORDER BY a.work_id",scholarId));
        }
        @Override public List<D> localInstitutions(){
            return query(c->SqlCatalog.docs(c,"SELECT payload FROM asap_document WHERE bucket='institutions' "+
                "AND (id<'OA-I' OR id>='OA-J') ORDER BY id"));
        }
        @Override public List<D> scholarsBy(String value,boolean orcid,boolean visibleOnly){
            String sql="SELECT d.payload FROM asap_scholar s JOIN asap_document d ON d.bucket='scholars' AND d.id=s.scholar_id WHERE "+
                (visibleOnly?"s.visible=1 AND ":"");
            return query(c->orcid?SqlCatalog.docs(c,sql+"s.orcid=? LIMIT 2",value):
                SqlCatalog.docs(c,sql+"(s.normalized_name=? OR s.short_name=?) ORDER BY s.scholar_id LIMIT 20",value,value));
        }
        @Override public D portalFor(String id){
            return query(c->SqlCatalog.docs(c,"SELECT d.payload FROM asap_portal p JOIN asap_document d ON d.bucket='portals' "+
                "AND d.id=p.portal_id WHERE p.scholar_id=? LIMIT 1",id).stream().findFirst().orElse(null));
        }
        @Override public List<D> publicationCandidates(D row){
            return query(c->SqlCatalog.docs(c,"SELECT d.payload FROM asap_work w JOIN asap_document d ON d.bucket='achievements' "+
                "AND d.id=w.work_id WHERE w.simulated=? AND (w.title_key=? OR (w.visible IN (0,1) AND w.quality_key=?))",
                Governance.simulated(row),SqlCatalog.titleKey(row.s("type"),row.s("title"),Records.year(row)),CatalogAudit.key(row)));
        }
        @Override public List<D> due(long now,int limit){
            return query(c->SqlCatalog.docs(c,"SELECT d.payload FROM (SELECT event_id,due_at FROM asap_index_due "+
                "WHERE due_at<=? ORDER BY due_at,event_id LIMIT ?) e JOIN asap_document d ON d.bucket='indexEvents' "+
                "AND d.id=e.event_id ORDER BY e.due_at,e.event_id",now,limit));
        }
        @Override public List<Entry> after(String b,String cursor,int limit){return query(c->{try(var p=c.prepareStatement(
            "SELECT id,payload FROM asap_document WHERE bucket=? AND id>? ORDER BY id LIMIT ?")){
            p.setString(1,b);p.setString(2,cursor);p.setInt(3,limit);
            var items=new ArrayList<Entry>();
            try(var r=p.executeQuery()){while(r.next())items.add(new Entry(r.getString(1),Json.read(r.getBytes(2))));}
            return items;
        }});}
        @Override public void save(String b,String i,D doc){tx(()->query(c->{try(var p=c.prepareStatement(
                "INSERT INTO asap_document(bucket,id,payload) VALUES (?,?,?) ON DUPLICATE KEY UPDATE payload=VALUES(payload)")){
            p.setString(1,b);p.setString(2,i);p.setString(3,Json.stringify(doc));p.executeUpdate();SqlCatalog.save(c,b,i,doc);markChanged(b);return null;
        }}));}
        @Override public void delete(String b,String i){tx(()->query(c->{try(var p=c.prepareStatement("DELETE FROM asap_document WHERE bucket=? AND id=?")){
            p.setString(1,b);p.setString(2,i);if(p.executeUpdate()>0){SqlCatalog.delete(c,b,i);markChanged(b);}return null;
        }}));}
    }
}
