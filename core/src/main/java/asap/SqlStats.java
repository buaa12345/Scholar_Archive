package asap;

import java.sql.*;
import java.util.*;
import static asap.Json.*;

/** Only aggregate buckets cross JDBC. Multi-valued filters use EXISTS to avoid multiplying counts. */
final class SqlStats {
    private static final String VISIBLE=" WHERE w.visible=1";
    private final StringBuilder where=new StringBuilder(VISIBLE);
    private final List<Object> args=new ArrayList<>();
    private SqlStats(D q,Set<String> fields){
        if(q.n("yearFrom")>0){where.append(" AND w.work_year>=?");args.add(q.n("yearFrom"));}
        if(q.n("yearTo")>0){where.append(" AND w.work_year BETWEEN 1 AND ?");args.add(q.n("yearTo"));}
        if(q.s("dataScope").equals("REAL"))where.append(" AND w.simulated=0");
        if(q.s("dataScope").equals("SIMULATED"))where.append(" AND w.simulated=1");
        filter("w.kind",q.ids("types"),"");
        filter("BINARY w.source_name",q.ids("sources"),"");
        filter("field_id",fields,"field");
        filter("institution_id",q.ids("institutionIds"),"institution");
    }
    private void filter(String column,Collection<String> values,String relation){
        if(values.isEmpty())return;
        String condition=column+" IN ("+String.join(",",Collections.nCopies(values.size(),"?"))+")";
        where.append(" AND ").append(relation.isEmpty()?condition:"EXISTS (SELECT 1 FROM asap_work_"+relation+
            " f WHERE f.work_id=w.work_id AND "+condition+")");
        args.addAll(values);
    }
    private PreparedStatement statement(Connection c,String select,String tail)throws SQLException{
        var p=c.prepareStatement(select+where+tail);
        for(int i=0;i<args.size();i++)p.setObject(i+1,args.get(i));
        return p;
    }
    private void groups(Connection c,String relation,Analytics.Rollup data)throws SQLException{
        String key=relation.isEmpty()?"":",a."+relation+"_id";
        String join=relation.isEmpty()?"":" JOIN asap_work_"+relation+" a ON a.work_id=w.work_id";
        var map=relation.equals("field")?data.fields:data.institutions;
        try(var p=statement(c,"SELECT w.kind,w.work_year,COUNT(*),SUM(w.citations)"+key+" FROM asap_work w"+join,
                " GROUP BY w.kind,w.work_year"+key);var r=p.executeQuery()){
            while(r.next()){
                var counts=relation.isEmpty()?data.totals:map.computeIfAbsent(r.getString(5),k->new Analytics.Counts());
                counts.add(r.getString(1),r.getLong(2),r.getLong(3),r.getLong(4));
            }
        }
    }
    static Analytics.Graph graph(Connection c,D q,Set<String> fields,String focus,String field,long limit)throws SQLException{
        var query=new SqlStats(q,fields);
        if(!focus.isBlank())query.filter("scholar_id",List.of(focus),"author");
        if(!field.isBlank())query.filter("field_id",List.of(field),"field");
        String membership=" FROM asap_work w JOIN asap_work_author a ON a.work_id=w.work_id "+
            "JOIN asap_scholar s ON s.scholar_id=a.scholar_id AND s.visible=1";
        var weights=new LinkedHashMap<String,Long>();
        var edges=new HashMap<Analytics.Edge,Long>();
        long nodes=0,pairs=0;
        // Count distinct works because a person may have more than one role on a record.
        try(var p=query.statement(c,"SELECT a.scholar_id,COUNT(DISTINCT w.work_id) AS n,COUNT(*) OVER()"+membership,
            " GROUP BY a.scholar_id ORDER BY (a.scholar_id=?) DESC,n DESC,BINARY a.scholar_id LIMIT ?")){
            p.setString(query.args.size()+1,focus);p.setLong(query.args.size()+2,limit);
            try(var r=p.executeQuery()){while(r.next()){
                weights.put(r.getString(1),r.getLong(2));nodes=r.getLong(3);
            }}
        }
        if(nodes<2)return new Analytics.Graph(weights,edges,nodes,0);
        // Window count preserves the true edge total even when none of the highest-ranked nodes are neighbors.
        String slots=String.join(",",Collections.nCopies(weights.size(),"?"));
        String pairJoin=" JOIN asap_work_author b ON b.work_id=w.work_id AND BINARY a.scholar_id<BINARY b.scholar_id "+
            "JOIN asap_scholar t ON t.scholar_id=b.scholar_id AND t.visible=1";
        String tail=" GROUP BY a.scholar_id,b.scholar_id ORDER BY (a.scholar_id IN ("+slots+") AND b.scholar_id IN ("+slots+
            ")) DESC,n DESC,BINARY a.scholar_id,BINARY b.scholar_id LIMIT 2000";
        try(var p=query.statement(c,"SELECT a.scholar_id,b.scholar_id,COUNT(DISTINCT w.work_id) AS n,COUNT(*) OVER()"+
            membership+pairJoin,tail)){
            int i=query.args.size();
            for(int copy=0;copy<2;copy++)for(String id:weights.keySet())p.setString(++i,id);
            try(var r=p.executeQuery()){while(r.next()){
                String a=r.getString(1),b=r.getString(2);pairs=r.getLong(4);
                if(weights.containsKey(a)&&weights.containsKey(b))edges.put(new Analytics.Edge(a,b),r.getLong(3));
            }}
        }
        return new Analytics.Graph(weights,edges,nodes,pairs);
    }
    static Analytics.Rollup aggregate(Connection c,D q,Set<String> fields,Index.Css css)throws SQLException{
        var query=new SqlStats(q,fields);
        var data=new Analytics.Rollup();
        // With no filters one published work is sufficient. Avoid materializing every authorship
        // and probing the entire works table to count each public scholar only once.
        try(var p=VISIBLE.contentEquals(query.where)
                ?c.prepareStatement("SELECT COUNT(*) FROM asap_scholar s WHERE s.visible=1 AND "+
                    "(SELECT 1 FROM asap_work_author a JOIN asap_work w ON w.work_id=a.work_id "+
                    "WHERE a.scholar_id=s.scholar_id AND w.visible=1 LIMIT 1)=1")
                :query.statement(c,"SELECT COUNT(DISTINCT s.scholar_id) FROM asap_work w "+
                    "JOIN asap_work_author a ON a.work_id=w.work_id JOIN asap_scholar s ON s.scholar_id=a.scholar_id AND s.visible=1","");
            var r=p.executeQuery()){r.next();data.scholarCount=r.getLong(1);}
        query.groups(c,"field",data);
        query.groups(c,"institution",data);
        if(css!=null&&q.isEmpty()&&caughtUp(c)){
            try{
                var summary=css.summary();
                try(var p=c.createStatement();var r=p.executeQuery("SELECT COUNT(*),COALESCE(SUM(citations),0) FROM asap_work WHERE visible=1")){
                    if(r.next()&&r.getLong(1)==summary.count&&r.getLong(2)==summary.citations){
                        data.totals=summary;
                        return data;
                    }
                }
            }catch(ApiError unavailable){/* Derived index offline or incomplete. Use the same RDS snapshot. */}
        }
        query.groups(c,"",data);
        return data;
    }
    private static boolean caughtUp(Connection c)throws SQLException{
        try(var p=c.createStatement();var r=p.executeQuery("SELECT 1 FROM asap_document WHERE bucket IN ('indexEvents','indexDead') LIMIT 1")){
            return !r.next();
        }
    }
}
