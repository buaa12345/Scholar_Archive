package asap;

import java.sql.*;
import java.util.*;
import static asap.Json.*;

/** Relational access paths maintained in the same transaction as the versioned document. */
final class SqlCatalog {
    private static final Map<String,String> TABLES=Map.of("achievements","work","scholars","scholar",
        "portals","portal","indexEvents","index_due");

    static void initialize(Connection c,boolean migrate)throws SQLException{
        if(migrate){
            // The plain-JDK harness has no Flyway. Spring applies the same resource before opening the store.
            try(var check=c.createStatement();var rows=check.executeQuery("SHOW TABLES LIKE 'asap_index_due'")){
                if(!rows.next()){
                    try(var ddl=c.createStatement()){
                        String sql=java.nio.file.Files.readString(java.nio.file.Path.of(
                            "spring-runtime/src/main/resources/db/migration/V4__catalog_relations.sql"));
                        for(String part:sql.split(";"))if(!part.isBlank())ddl.execute(part);
                    }catch(java.io.IOException error){throw new SQLException("Apply migration V4 before startup",error);}
                }
            }
        }
        try(var check=c.createStatement();var rows=check.executeQuery("SELECT COUNT(*) FROM asap_transaction_lock WHERE id BETWEEN 1 AND 4")){
            if(!rows.next()||rows.getInt(1)!=4)throw new SQLException("Missing V4 catalog migration");
        }
    }

    // A restart resumes at the previous committed page. New writes are already dual-written.
    static void backfill(Store.Sql store){
        for(String b:List.of("fields","institutions","scholars","portals","achievements","indexEvents")){
            String mark="catalog-v4-"+b;
            while(store.tx(()->{
                D state=store.find("meta",mark);
                if(state!=null&&state.b("done"))return false;
                var entries=store.after(b,state==null?"":state.s("cursor"),250);
                store.query(c->{
                    for(var entry:entries)save(c,b,entry.id(),entry.value());
                    return null;
                });
                boolean more=entries.size()==250;
                store.save("meta",mark,d("done",!more,"cursor",more?entries.get(249).id():""));
                return more;
            })){}
        }
    }
    private static void bind(PreparedStatement p,List<?> values)throws SQLException{
        int i=1;
        for(Object v:values)p.setObject(i++,v);
    }
    private static void update(Connection c,String sql,Object... values)throws SQLException{
        try(var p=c.prepareStatement(sql)){bind(p,Arrays.asList(values));p.executeUpdate();}
    }
    static List<D> docs(Connection c,String sql,Object... values)throws SQLException{
        try(var p=c.prepareStatement(sql)){
            bind(p,Arrays.asList(values));
            var out=new ArrayList<D>();
            try(var r=p.executeQuery()){while(r.next())out.add(Json.read(r.getBytes(1)));}
            return out;
        }
    }
    static void delete(Connection c,String bucket,String id)throws SQLException{
        String table=TABLES.get(bucket);
        if(table!=null)update(c,"DELETE FROM asap_"+table+" WHERE "+(table.equals("index_due")?"event":table)+"_id=?",id);
        else if(bucket.equals("fields")||bucket.equals("institutions"))
            update(c,"DELETE FROM asap_reference WHERE category=? AND ref_id=?",bucket,id);
    }
    static String titleKey(String kind,String title,long year){return signature(List.of(kind,lower(title),year));}
    static void save(Connection c,String bucket,String id,D row)throws SQLException{
        switch(bucket){
            case "indexEvents"->update(c,"INSERT INTO asap_index_due VALUES (?,?) ON DUPLICATE KEY UPDATE due_at=VALUES(due_at)",id,row.n("next"));
            case "portals"->update(c,"INSERT INTO asap_portal VALUES (?,?) ON DUPLICATE KEY UPDATE scholar_id=VALUES(scholar_id)",id,Records.scholarId(row.s("scholarId")));
            case "fields","institutions"->update(c,"INSERT INTO asap_reference VALUES (?,?,?) ON DUPLICATE KEY UPDATE search_text=VALUES(search_text)",
                bucket,id,lower(row.s("name")+" "+Discovery.LABELS.getOrDefault(id,"")));
            case "scholars"->{
                String orcid=Evidence.canonicalOrcid(row.s("orcid"));
                // Delete also clears the old many-to-many associations by cascade.
                delete(c,bucket,id);
                update(c,"INSERT INTO asap_scholar VALUES (?,?,?,?,?,?,?,?)",id,Records.visible(row),row.s("name"),
                    Governance.compare(row.s("name")),shortName(row),lower(row.s("name")+" "+row.s("title")),orcid,
                    row.b("orcidPublic")?orcid.replace("-","").toLowerCase(Locale.ROOT):"");
                associations(c,"scholar",id,"field",row.ids("fieldIds"));
                associations(c,"scholar",id,"institution",row.ids("institutionIds"));
            }
            case "achievements"->{
                delete(c,bucket,id);
                update(c,"INSERT INTO asap_work VALUES (?,?,?,?,?,?,?,?,?,?)",workValues(id,row).toArray());
                try(var p=c.prepareStatement("INSERT INTO asap_work_author VALUES (?,?,?,?,?,?)")){
                    int i=0;
                    for(D a:row.rows("authors")){
                        String sid=Records.scholarId(a.s("scholarId"));
                        bind(p,Arrays.asList(id,++i,sid.isBlank()?null:sid,a.s("name"),a.s("contributorRole"),a.b("correspondingAuthor")));
                        p.addBatch();
                    }
                    if(i>0)p.executeBatch();
                }
                associations(c,"work",id,"field",row.rows("fields").stream().map(f->f.s("fieldId")).toList());
                associations(c,"work",id,"institution",row.rows("institutions").stream().map(f->f.s("institutionId")).toList());
            }
            default->{}
        }
    }
    static List<Object> workValues(String id,D row){
        long year=Records.year(row);
        return Arrays.asList(id,row.s("type"),year,Records.visible(row),
            Governance.simulated(row),row.s("type").equals("PAPER")?Math.max(0,row.o("paper").n("citationCount")):0,
            row.o("source").s("name"),row.get("_dedup"),titleKey(row.s("type"),row.s("title"),year),CatalogAudit.key(row));
    }
    static String shortName(D row){return Governance.compare(row.s("name").split("[（(]",2)[0]);}
    private static void associations(Connection c,String entity,String id,String kind,List<String> refs)throws SQLException{
        if(refs.isEmpty())return;
        try(var p=c.prepareStatement("INSERT INTO asap_"+entity+"_"+kind+" VALUES (?,?)")){
            for(String ref:new LinkedHashSet<>(refs))if(!ref.isBlank()){
                p.setString(1,id);p.setString(2,ref);p.addBatch();
            }
            p.executeBatch();
        }
    }
    // Process each work only once even if the same scholar has multiple contributor roles.
    static D profile(Connection c,String scholar,List<String> hidden,D q,boolean countsOnly)throws SQLException{
        String from=" FROM (SELECT DISTINCT work_id FROM asap_work_author WHERE scholar_id=?) a "+
            "JOIN asap_work w ON w.work_id=a.work_id WHERE w.visible=1";
        var params=new ArrayList<Object>();
        params.add(scholar);
        if(!hidden.isEmpty()){
            from+=" AND w.work_id NOT IN ("+String.join(",",Collections.nCopies(hidden.size(),"?"))+")";
            params.addAll(hidden);
        }
        List<String> types=q.ids("types");
        if(!types.isEmpty()){
            from+=" AND w.kind IN ("+String.join(",",Collections.nCopies(types.size(),"?"))+")";
            params.addAll(types);
        }
        if(q.n("yearFrom")>0){from+=" AND w.work_year>=?";params.add(q.n("yearFrom"));}
        if(q.n("yearTo")>0){from+=" AND w.work_year BETWEEN 1 AND ?";params.add(q.n("yearTo"));}
        D counts=d();
        for(String type:Records.TYPE_ORDER)counts.put(type,0L);
        long total=0;
        try(var p=c.prepareStatement("SELECT w.kind,COUNT(*)"+from+" GROUP BY w.kind")){
            bind(p,params);
            try(var rows=p.executeQuery()){
                while(rows.next()){counts.put(rows.getString(1),rows.getLong(2));total+=rows.getLong(2);}
            }
        }
        if(countsOnly)return counts.with("total",total);
        long page=Math.max(1,q.n("page")),size=q.containsKey("pageSize")?q.n("pageSize"):20;
        var result=d("list",List.of(),"total",total,"page",page,"pageSize",size);
        if(total==0||page-1>(total-1)/size)return result;
        String order=q.s("sort").equals("citations_desc")?"citations":"work_year";
        params.add(size);params.add((page-1)*size);
        var works=docs(c,"SELECT d.payload FROM (SELECT w.work_id,w."+order+" AS sort_value"+from+
            " ORDER BY sort_value DESC,w.work_id LIMIT ? OFFSET ?) page_rows "+
            "JOIN asap_document d ON d.bucket='achievements' AND d.id=page_rows.work_id "+
            "ORDER BY page_rows.sort_value DESC,page_rows.work_id",params.toArray());
        return result.with("list",works.stream().map(Records::summary).toList());
    }
    static Map<String,Map<String,D>> searchMetadata(Connection c,Map<String,List<String>> keys)throws SQLException{
        var filters=new StringJoiner(" OR ");
        var params=new ArrayList<String>();
        keys.forEach((bucket,ids)->{
            if(ids.isEmpty())return;
            filters.add("(bucket=? AND id IN ("+String.join(",",Collections.nCopies(ids.size(),"?"))+"))");
            params.add(bucket);
            params.addAll(ids);
        });
        var rows=new HashMap<String,Map<String,D>>();
        if(params.isEmpty())return rows;
        try(var p=c.prepareStatement("SELECT bucket,id,payload FROM asap_document WHERE "+filters)){
            bind(p,params);
            try(var r=p.executeQuery()){
                while(r.next())rows.computeIfAbsent(r.getString(1),k->new HashMap<>()).put(r.getString(2),Json.read(r.getBytes(3)));
            }
        }
        return rows;
    }

    // Search the normalized V4 projection (including English aliases). Only fetch the page's JSON.
    static D institutions(Connection c,D q)throws SQLException{
        String filter=" FROM asap_reference WHERE category='institutions'";
        String term=lower(q.s("q"));
        var params=new ArrayList<Object>();
        if(!term.isBlank()){
            filter+=" AND LOCATE(?,BINARY search_text)>0";
            params.add(term);
        }
        long total;
        try(var count=c.prepareStatement("SELECT COUNT(*)"+filter)){
            bind(count,params);
            try(var rows=count.executeQuery()){rows.next();total=rows.getLong(1);}
        }
        long page=Math.max(1,q.n("page")),size=q.containsKey("pageSize")?q.n("pageSize"):20;
        D result=d("page",page,"pageSize",size,"total",total,"list",List.of());
        if(total==0||page-1>(total-1)/size)return result;
        params.add(size);params.add((page-1)*size);
        return result.with("list",docs(c,"SELECT d.payload FROM (SELECT ref_id"+filter+
            " ORDER BY ref_id LIMIT ? OFFSET ?) refs JOIN asap_document d ON d.bucket='institutions'"+
            " AND d.id=refs.ref_id ORDER BY refs.ref_id",params.toArray()));
    }

    private static String refMatch(String kind){
        return "EXISTS (SELECT 1 FROM asap_scholar_"+kind+" l JOIN asap_reference r ON r.category='"+kind+
            "s' AND r.ref_id=l."+kind+"_id WHERE l.scholar_id=s.scholar_id AND LOCATE(?,BINARY r.search_text)>0)";
    }
    static D directory(Connection c,D q)throws SQLException{
        String filter=" FROM asap_scholar s WHERE s.visible=1";
        var params=new ArrayList<Object>();
        String word=lower(q.s("q"));
        if(!word.isBlank()){
            params.add(word.replaceFirst("^https?://orcid[.]org/","").replace("-",""));
            var parts=new ArrayList<String>();
            for(String token:word.split("\\s+")){
                parts.add("(LOCATE(?,BINARY s.profile_text)>0 OR "+refMatch("field")+" OR "+refMatch("institution")+")");
                Collections.addAll(params,token,token,token);
            }
            filter+=" AND ((s.public_orcid<>'' AND s.public_orcid=?) OR ("+String.join(" AND ",parts)+"))";
        }
        long total;
        try(var count=c.prepareStatement("SELECT COUNT(*)"+filter)){
            bind(count,params);
            try(var rows=count.executeQuery()){rows.next();total=rows.getLong(1);}
        }
        long page=Math.max(1,q.n("page")),size=q.containsKey("pageSize")?q.n("pageSize"):20;
        params.add(size);params.add((page-1)*size);
        var rows=new ArrayList<D>();
        String sql="SELECT d.payload,(SELECT JSON_UNQUOTE(JSON_EXTRACT(pd.payload,'$.bindingStatus'))"+
            " FROM asap_portal p JOIN asap_document pd ON pd.bucket='portals' AND pd.id=p.portal_id"+
            " WHERE p.scholar_id=a.scholar_id ORDER BY p.portal_id LIMIT 1) FROM (SELECT s.scholar_id,s.display_name"+filter+
            " ORDER BY s.display_name,s.scholar_id LIMIT ? OFFSET ?) a JOIN asap_document d ON d.bucket='scholars' AND d.id=a.scholar_id"+
            " ORDER BY a.display_name,a.scholar_id";
        try(var p=c.prepareStatement(sql)){
            bind(p,params);
            try(var r=p.executeQuery()){
                while(r.next())rows.add(Json.read(r.getBytes(1)).with("bindingStatus",r.getString(2)));
            }
        }
        return d("list",rows,"total",total,"page",page,"pageSize",size);
    }
}
