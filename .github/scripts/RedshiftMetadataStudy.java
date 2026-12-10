import java.sql.*;
import java.util.*;

class RedshiftMetadataStudy {
    static final String tag = "mbmd" + System.getenv("GITHUB_RUN_ID") + "_" + System.getenv("GITHUB_RUN_ATTEMPT");
    static final String left = tag + "a", right = tag + "b", reader = tag + "r";
    static final String base = """
        SELECT c.column_name AS name, c.data_type AS "database-type", c.ordinal_position - 1 AS "database-position",
               c.table_schema AS "table-schema", c.table_name AS "table-name", pk.column_name IS NOT NULL AS "pk?",
               CASE WHEN c.remarks <> '' THEN c.remarks ELSE NULL END AS "field-comment"
          FROM svv_columns c LEFT JOIN
          (SELECT tc.table_schema, tc.table_name, kc.column_name
             FROM information_schema.table_constraints tc
             JOIN information_schema.key_column_usage kc ON tc.constraint_name = kc.constraint_name
              AND tc.table_schema = kc.table_schema AND tc.table_name = kc.table_name
            WHERE tc.constraint_type = 'PRIMARY KEY' %s) pk
          ON c.table_schema = pk.table_schema AND c.table_name = pk.table_name AND c.column_name = pk.column_name
         WHERE c.table_schema !~ '^information_schema|catalog_history|pg_' AND c.table_schema IN (?) AND c.table_name IN (?)
         ORDER BY "table-schema","table-name","database-position"
        """;
    record Sample(String id, long micros) {}
    static final List<Sample> samples = new ArrayList<>();
    static void run(Connection c, String sql) throws SQLException {
        try (var st = c.createStatement()) { st.execute(sql); }
    }
    static List<List<String>> rows(Connection c, String query, String... values) throws SQLException {
        try (var st = c.prepareStatement(query)) {
            for (int i = 0; i < values.length; i++) st.setString(i+1, values[i]);
            try (var rs = st.executeQuery()) {
                var data = new ArrayList<List<String>>();
                while (rs.next()) {
                    var row = new ArrayList<String>();
                    for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) row.add(rs.getString(i));
                    data.add(row);
                }
                return data;
            }
        }
    }
    static List<List<String>> read(Connection c, String schema, boolean candidate, String id, boolean explain) throws SQLException {
        var extra = candidate ? "AND tc.table_schema = ? AND tc.table_name = ? AND kc.table_schema = ? AND kc.table_name = ?" : "";
        var params = candidate ? new String[]{schema,"sample",schema,"sample",schema,"sample"} : new String[]{schema,"sample"};
        var sql = (explain ? "EXPLAIN " : "") + "/* " + id + " */ " + base.formatted(extra);
        long start = System.nanoTime();
        var result = rows(c, sql, params);
        if (!explain) samples.add(new Sample(id, (System.nanoTime()-start)/1000));
        return result;
    }
    static void compare(Connection c, String schema,String role,int n, int expected) throws SQLException {
        for(int i=0;i<n;i++){
            String id = tag+"_"+role+"_"+schema.charAt(schema.length()-1)+"_"+i;
            boolean first = i%2==1;
            var a = read(c,schema,first,id+(first?"_new":"_old"),false);
            var b = read(c,schema,!first,id+(first?"_old":"_new"),false);
            if (!a.equals(b) || (expected >= 0 && a.size()!=expected)) throw new AssertionError("metadata mismatch "+id+" counts "+a.size()+","+b.size());
            if (i==0) System.out.println("EQUAL "+role+" schema="+schema.charAt(schema.length()-1)+" rows="+a.stream().map(r->Arrays.asList(r.get(0),r.get(1),r.get(2),r.get(5),r.get(6))).toList());
        }
    }
    static void study(Connection c) throws Exception {
        run(c,"set enable_result_cache_for_session to off");
        run(c,"create schema "+left);
        try {
            run(c,"create schema "+right);
            try {
                run(c,"create table "+left+".sample (a int not null, b int not null, label varchar(20), primary key(a,b))");
                run(c,"comment on column "+left+".sample.label is 'catalog probe'");
                run(c,"create table "+right+".sample (b bigint)");
                var oldPlan = read(c,left,false,tag+"_plan_a",true);
                var newPlan = read(c,left,true,tag+"_plan_b",true);
                System.out.println("EXPLAIN equality="+oldPlan.equals(newPlan)+" lines="+oldPlan.size()+","+newPlan.size());
                for(var plan : List.of(oldPlan,newPlan)) {
                    System.out.println("PLAN "+(plan==oldPlan?"old":"new"));
                    for(var line:plan) System.out.println(line.get(0));
                }
                compare(c,left,"owner",8,3);
                compare(c,right,"owner",2,1);
                for(int i=0;i<4;i++) {
                    String id=tag+"_columns_"+i;
                    long start=System.nanoTime();
                    var columns=rows(c,"/* "+id+" */ select c.column_name,c.data_type,c.ordinal_position-1,c.table_schema,c.table_name,c.remarks from svv_columns c where c.table_schema !~ '^information_schema|catalog_history|pg_' and c.table_schema in (?) and c.table_name in (?) order by c.table_schema,c.table_name,c.ordinal_position",left,"sample");
                    samples.add(new Sample(id,(System.nanoTime()-start)/1000));
                    if(columns.size()!=3) throw new AssertionError("column-only control");
                }
                run(c,"alter table "+left+".sample add column added date");
                compare(c,left,"ddl",2,4);
                run(c,"create user "+reader+" password disable");
                try {
                    run(c,"grant usage on schema "+left+" to "+reader);
                    run(c,"grant select on "+left+".sample to "+reader);
                    run(c,"set session authorization "+reader);
                    try {
                        compare(c,left,"reader",2,4);
                        compare(c,right,"hidden",2,-1);
                    } finally {run(c,"reset session authorization");}
                } finally {
                    run(c,"revoke all on "+left+".sample from "+reader);
                    run(c,"revoke all on schema "+left+" from "+reader);
                    run(c,"drop user "+reader);
                }
            } finally {run(c,"drop schema "+right+" cascade");}
        } finally {run(c,"drop schema "+left+" cascade");}
    }
    public static void main(String[] args) throws Exception {
        Properties props = new Properties();
        props.setProperty("user",System.getenv("MB_REDSHIFT_TEST_USER"));
        props.setProperty("password",System.getenv("MB_REDSHIFT_TEST_PASSWORD"));
        props.setProperty("ssl","true");
        try(var c = DriverManager.getConnection("jdbc:redshift://"+System.getenv("MB_REDSHIFT_TEST_HOST")+":5439/"+System.getenv("MB_REDSHIFT_TEST_DB"),props)) {
            if ("diagnostics".equals(System.getenv("CATALOG_VARIANT"))) {
                String h="select query_id,transaction_id,start_time,end_time,service_class_id,service_class_name,query_type,compute_type,result_cache_hit,execution_time from sys_query_history where start_time between timestamp '2026-12-10 19:27:00' and timestamp '2026-12-10 19:47:00' and query_text like '/* mdc_48628398736 %'";
                System.out.println("CLASS "+rows(c,"select service_class_id,trim(service_class_name),trim(query_type),trim(compute_type),result_cache_hit,count(*) from ("+h+") h group by 1,2,3,4,5"));
                System.out.println("STEPS "+rows(c,"select trim(d.metrics_level),count(distinct d.query_id),count(*) from ("+h+") h join sys_query_detail d using(query_id) group by 1"));
                System.out.println("STL "+rows(c,"select count(distinct h.query_id),count(*) from ("+h+") h join stl_query q on q.xid=h.transaction_id and q.starttime between h.start_time and h.end_time and q.endtime between h.start_time and h.end_time"));
                System.out.println("CONTROL "+rows(c,"select count(*) from (select query_id from sys_query_history where execution_time>0 and start_time between timestamp '2026-12-10 19:27:00' and timestamp '2026-12-10 19:47:00' limit 10) h join sys_query_detail d using(query_id)"));
                return;
            }
            if ("true".equals(System.getenv("STUDY_ORIGINAL_PROFILE"))) {
                var history=rows(c,"select query_id,start_time,end_time,elapsed_time,queue_time,planning_time,compile_time,execution_time,lock_wait_time,result_cache_hit,regexp_substr(query_text,'(incremental_twice|switch_incr_to_non_incr|switch_non_incr_to_incr)_[a-z0-9_]+') from sys_query_history where user_id=(select usesysid from pg_user where usename=current_user) and start_time between timestamp '2026-12-09 21:35:00' and timestamp '2026-12-09 21:56:00' and query_text ilike '%svv_columns%' and query_text ilike '%key_column_usage%' order by start_time");
                for(var r:history) System.out.println("PROFILE_SQL "+r);
            }
            for (var r : rows(c,"select split_part(trim(query_text),' ',3),query_id,start_time,end_time,elapsed_time,queue_time,planning_time,compile_time,execution_time,lock_wait_time,result_cache_hit from sys_query_history where query_text like ? order by start_time","/* mdc_"+System.getenv("GITHUB_RUN_ID")+" %"))
                System.out.println("TRANSFORM_SQL "+r);
            try { study(c); } finally {
                var hist = rows(c,"select trim(query_text),query_id,elapsed_time,queue_time,planning_time,compile_time,execution_time,lock_wait_time,result_cache_hit from sys_query_history where session_id=pg_backend_pid() and query_text like ? order by query_id","/* "+tag+"%");
                for(var s:samples) {
                    var hit=hist.stream().filter(r->r.get(0).startsWith("/* "+s.id()+" */")).findFirst();
                    System.out.println("SAMPLE "+s.id()+" "+s.micros()+" "+hit.map(r->r.subList(1,r.size()).toString()).orElse("missing"));
                }
            }
        }
    }
}
