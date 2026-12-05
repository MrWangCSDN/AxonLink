package com.axonlink.ai.replay.dbissue;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;
import java.sql.*;
import java.util.*;
import java.util.function.Supplier;

@Repository
public class ReplayDatabaseIssueDao {
    private static final String TECHNOLOGY_OWNER_FIELD="technologyOwnerDisplay";
    private record HeaderFilter(String field,String parameter,String column,boolean numeric) {
        String columnSql(){
            return switch(field){
                case "domain" -> DOMAIN_SQL;
                case "owner" -> OWNER_SQL;
                case TECHNOLOGY_OWNER_FIELD -> TECHNOLOGY_OWNER_SQL;
                default -> "i."+column;
            };
        }
        String valueSql(){return field.equals("plannedCompletionDate")?"COALESCE(CAST(i.planned_completion_date AS CHAR(10)),'')":field.equals("reviewStatus")?REVIEW_DISPLAY_SQL:numeric?"CONCAT('',"+columnSql()+")":"COALESCE("+columnSql()+",'')";}
    }
    private static final String REVIEW_DISPLAY_SQL="CASE WHEN i.review_status='待审核' THEN '待审核' WHEN i.review_status='已审核' AND TRIM(COALESCE(i.review_reason,''))='' THEN '已审核（未填写原因）' WHEN i.review_status='已审核' THEN '已审核（已填写原因）' ELSE '' END";
    private static final List<HeaderFilter> HEADER_FILTERS=List.of(
            new HeaderFilter("issueId","issueIds","issue_id",false),
            new HeaderFilter("tableName","tableNames","table_name",false),
            new HeaderFilter("tableComment","tableComments","table_comment",false),
            new HeaderFilter("domain","domains","domain_name",false),
            new HeaderFilter("owner","owners","owner_display",false),
            new HeaderFilter(TECHNOLOGY_OWNER_FIELD,"technologyOwners","technology_owner_display",false),
            new HeaderFilter("cooperationPerson","cooperationPersons","cooperation_person_display",false),
            new HeaderFilter("issueLevel","issueLevels","issue_level",false),
            new HeaderFilter("fieldName","fieldNames","field_name",false),
            new HeaderFilter("differenceCount","differenceCounts","difference_count",true),
            new HeaderFilter("plannedCompletionDate","plannedCompletionDates","planned_completion_date",false),
            new HeaderFilter("defectRepairDate","defectRepairDates","defect_repair_date",false),
            new HeaderFilter("batchNo","batchNos","batch_no",false),
            new HeaderFilter("issueStatus","issueStatuses","issue_status",false),
            new HeaderFilter("reviewStatus","reviewStatuses","review_status",false),
            new HeaderFilter("issueType","issueTypes","issue_type",false));
    public record TableIdentity(String tableName, String batchNo) {
        public TableIdentity {
            tableName = text(tableName).trim().toLowerCase(Locale.ROOT);
            batchNo = text(batchNo).trim();
        }

        public TableIdentity(String tableName) {
            this(tableName, "");
        }

        static TableIdentity of(Map<String, Object> row) {
            return new TableIdentity(text(row.get("tableName")), text(row.get("batchNo")));
        }
    }

    private record ResolvedSource(String tableName, String displayName, String configurationName) { }
    private record SourcePersonnel(String identity, String name, String domain, String owner,
                                   String developerUsernames, String tableComment) { }
    public record TechnologyOwnerRegistration(TableIdentity table, String identity, String name,
                                               String domain, String owner, String tableComment,
                                               String developerUsernames) {
        public TechnologyOwnerRegistration(TableIdentity table, String identity, String name,
                                            String domain, String owner, String tableComment) {
            this(table, identity, name, domain, owner, tableComment, "");
        }
    }
    public record RegistrationVersion(long id, String versionNo, java.time.LocalDateTime generatedAt,
                                      String generatedName, int tableCount, int fieldCount) {}
    private static final int MAX_FILTER_CANDIDATES=500;
    private static final String DOMAIN_SQL="COALESCE(registration.domain_name,'')";
    private static final String OWNER_SQL="COALESCE(registration.developer_display,'')";
    private static final String TECHNOLOGY_OWNER_SQL="COALESCE(registration.technology_owner_display,'')";
    private static final String FROZEN_SOURCE_SQL = """
            CASE WHEN snapshot.registration_type='CUSTOM_SQL' THEN NULLIF(TRIM(snapshot.source_table_name),'')
                 ELSE COALESCE(NULLIF(TRIM(snapshot.source_table_name),''),snapshot.table_name) END
            """;
    private static final String UNBOUND_SOURCE_SQL = """
            CASE WHEN EXISTS (SELECT 1 FROM dii_replay_db_compare_registration current_registration
                               WHERE LOWER(current_registration.table_name)=LOWER(i.table_name)
                                 AND (current_registration.registration_type='CUSTOM_SQL'
                                      OR NULLIF(TRIM(current_registration.source_table_name),'') IS NOT NULL)
                                 AND LOWER(TRIM(COALESCE(current_registration.source_table_name,'')))<>
                                     LOWER(TRIM(current_registration.table_name))) %s THEN NULL
                 ELSE i.table_name END
            """;
    private static final String HISTORICAL_ALIAS_SQL = """
            OR EXISTS (SELECT 1 FROM dii_replay_db_compare_version_table historical_registration
                        WHERE LOWER(historical_registration.table_name)=LOWER(i.table_name)
                          AND (historical_registration.registration_type='CUSTOM_SQL'
                               OR NULLIF(TRIM(historical_registration.source_table_name),'') IS NOT NULL)
                          AND LOWER(TRIM(COALESCE(historical_registration.source_table_name,'')))<>
                              LOWER(TRIM(historical_registration.table_name)))
            """;
    private static final String ISSUE_SOURCE_SQL = """
            CASE WHEN binding.registration_version_id IS NOT NULL THEN
                 (SELECT CASE WHEN COUNT(*)=1 THEN MAX(%s) END
                    FROM dii_replay_db_compare_version_table snapshot
                    JOIN dii_replay_db_compare_version snapshot_version ON snapshot_version.id=snapshot.version_id
                   WHERE snapshot.version_id=binding.registration_version_id
                     AND LOWER(snapshot.table_name)=LOWER(i.table_name))
                 ELSE %s END
            """;
    private static final String LATEST_BATCH_JOIN = """
             LEFT JOIN (SELECT batch_no FROM dii_replay_database_issue_batch
                        ORDER BY batch_date DESC, imported_at DESC, batch_no DESC LIMIT 1) latest ON 1=1
            """;
    private static final String VISIBLE_ISSUE_SQL = """
            i.issue_status<>'不参与比对'
            AND (latest.batch_no IS NULL OR i.issue_status IN ('已修复','无需处理') OR %s)
            """.formatted(batchMemberSql("latest.batch_no"));
    // A later absence supersedes an earlier appearance in the same batch. Legacy rows may lack import history.
    private static String batchMemberSql(String batchExpression) {
        return """
                COALESCE((SELECT CASE WHEN h.incoming_snapshot IS NULL THEN 0 ELSE 1 END
                            FROM dii_replay_database_issue_history h
                           WHERE h.issue_id=i.id AND h.batch_no=%s AND h.import_event=1
                           ORDER BY h.operation_at DESC,h.id DESC LIMIT 1),
                         CASE WHEN i.batch_no=%s THEN 1 ELSE 0 END)=1
                """.formatted(batchExpression, batchExpression);
    }

    Set<Long> batchMemberIds(String batchNo) {
        boolean registered = Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM dii_replay_database_issue_batch WHERE batch_no=?)",
                Boolean.class, batchNo));
        String sql = "SELECT i.id FROM dii_replay_database_issue i WHERE " + batchMemberSql("?");
        if (registered) {
            return new HashSet<>(jdbc.queryForList(sql, Long.class, batchNo, batchNo));
        }
        // New imports usually match no rows in the batch_no index. Older unregistered rows still use their history.
        return new HashSet<>(jdbc.queryForList(sql + " AND i.batch_no=?", Long.class, batchNo, batchNo, batchNo));
    }

    // Automatic repairs retain the last actual batch_no, so it also covers rows without import history.
    private static final String OCCURRENCES_SQL="SELECT issue_id AS issue_row_id,batch_no FROM dii_replay_database_issue_history WHERE import_event=1 AND incoming_snapshot IS NOT NULL UNION SELECT id AS issue_row_id,batch_no FROM dii_replay_database_issue";
    private record QueryWhere(String sql,List<Object> args) {}
    private static final String PLAN_DATE_COUNT_SQL = "(SELECT COUNT(*) FROM dii_replay_database_issue_plan_date_change pc WHERE pc.replay_issue_id=i.id) AS plan_date_change_count";
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ObjectMapper json=new ObjectMapper();
    public ReplayDatabaseIssueDao(JdbcTemplate diiResultJdbcTemplate){
        jdbc=diiResultJdbcTemplate;tx=new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
    }
    public <T>T writing(Supplier<T> work){return tx.execute(status->{jdbc.queryForObject("SELECT id FROM dii_replay_database_issue_write_lock WHERE id=1 FOR UPDATE",Integer.class);return work.get();});}
    public Map<String,Object> find(long id){var rows=jdbc.query("SELECT i.*,"+PLAN_DATE_COUNT_SQL+" FROM dii_replay_database_issue i WHERE i.id=?",this::row,id);return rows.isEmpty()?null:rows.get(0);}
    public Map<String,Object> findByIssueId(String issueId){var rows=jdbc.query("SELECT i.*,"+PLAN_DATE_COUNT_SQL+" FROM dii_replay_database_issue i WHERE i.issue_id=?",this::row,issueId);return rows.isEmpty()?null:rows.get(0);}
    public List<Map<String,Object>> current(){return jdbc.query("SELECT i.*,"+PLAN_DATE_COUNT_SQL+" FROM dii_replay_database_issue i ORDER BY i.id",this::row);}
    public void insert(Map<String,Object> r){
        var keys=new GeneratedKeyHolder();
        jdbc.update(connection->{var ps=connection.prepareStatement("INSERT INTO dii_replay_database_issue(issue_id,table_name,table_comment,domain_name,owner_display,issue_level,field_name,difference_count,total_528,total_ccbs,batch_no,batch_date,issue_status,issue_type,review_status,review_reason,defect_repair_date,cooperation_person_display,planned_completion_date,data_snapshot) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",Statement.RETURN_GENERATED_KEYS);
            Object[] values=values(r);for(int i=0;i<values.length;i++)ps.setObject(i+1,values[i]);return ps;},keys);
        r.put("id",Objects.requireNonNull(keys.getKey()).longValue());r.put("version",0L);
    }
    public void update(Map<String,Object> r){
        Object[] values=values(r);var args=new ArrayList<>(Arrays.asList(values));args.add(r.get("id"));args.add(r.get("version"));
        int changed=jdbc.update("UPDATE dii_replay_database_issue SET issue_id=?,table_name=?,table_comment=?,domain_name=?,owner_display=?,issue_level=?,field_name=?,difference_count=?,total_528=?,total_ccbs=?,batch_no=?,batch_date=?,issue_status=?,issue_type=?,review_status=?,review_reason=?,defect_repair_date=?,cooperation_person_display=?,planned_completion_date=?,data_snapshot=?,version=version+1 WHERE id=? AND version=?",args.toArray());
        if(changed!=1)throw new ReplayDatabaseIssueConflictException();
        r.put("version",((Number)r.get("version")).longValue()+1);
    }
    private Object[] values(Map<String,Object> r){return new Object[]{r.get("issueId"),r.get("tableName"),r.get("tableComment"),r.get("domain"),r.get("owner"),r.get("issueLevel"),r.get("fieldName"),r.get("differenceCount"),r.getOrDefault("total528",0L),r.getOrDefault("totalCcbs",0L),r.get("batchNo"),java.sql.Date.valueOf(ReplayDatabaseIssueExcelParser.batchDate((String)r.get("batchNo"))),r.get("issueStatus"),r.get("issueType"),text(r.get("reviewStatus")),text(r.get("reviewReason")),text(r.get("defectRepairDate")),text(r.get("cooperationPerson")),text(r.get("plannedCompletionDate")).isBlank()?null:java.sql.Date.valueOf(text(r.get("plannedCompletionDate"))),encode(r)};}
    private Map<String,Object> row(ResultSet rs,int n)throws SQLException{var r=decode(rs.getString("data_snapshot"));r.put("tableName",rs.getString("table_name"));r.put("batchNo",rs.getString("batch_no"));r.put("plannedCompletionDate",text(rs.getDate("planned_completion_date")));r.put("plannedCompletionDateChangeCount",rs.getLong("plan_date_change_count"));r.put("id",rs.getLong("id"));r.put("version",rs.getLong("version"));r.put("differenceCount",rs.getLong("difference_count"));r.put("total528",rs.getLong("total_528"));r.put("totalCcbs",rs.getLong("total_ccbs"));r.put("reviewStatus",text(rs.getString("review_status")));r.put("reviewReason",text(rs.getString("review_reason")));r.put("defectRepairDate",text(rs.getString("defect_repair_date")));r.put("cooperationPerson",text(rs.getString("cooperation_person_display")));return r;}
    private Map<String,Object> joinedRow(ResultSet rs,int n)throws SQLException{
        var r=row(rs,n);
        r.put("domain",rs.getString("mapped_domain"));
        r.put("owner",rs.getString("mapped_owner"));
        r.put(TECHNOLOGY_OWNER_FIELD,rs.getString("mapped_technology_owner"));
        return r;
    }
    public static String reviewDisplay(Map<String,Object> row){String state=text(row.get("reviewStatus"));return state.equals("待审核")?state:state.equals("已审核")?(text(row.get("reviewReason")).trim().isEmpty()?"已审核（未填写原因）":"已审核（已填写原因）"):"";}
    public Map<String,Object> list(Map<String,?> criteria){
        String order=orderBy(criteria);var where=where(criteria,null);var args=new ArrayList<>(where.args());
        String from=issueFrom();
        long total=Objects.requireNonNull(jdbc.queryForObject("SELECT COUNT(*)"+from+where.sql(),Long.class,args.toArray()));
        int limit=Math.max(1,Math.min(integer(first(criteria.get("limit")),50),200)),offset=Math.max(0,integer(first(criteria.get("offset")),0));
        args.add(limit);args.add(offset);
        var items=jdbc.query("SELECT i.*,"+PLAN_DATE_COUNT_SQL+","+DOMAIN_SQL+" AS mapped_domain,"+OWNER_SQL
                +" AS mapped_owner,"+TECHNOLOGY_OWNER_SQL+" AS mapped_technology_owner"
                +from+where.sql()+" ORDER BY "+order+" LIMIT ? OFFSET ?",this::joinedRow,args.toArray());
        addOccurrenceBatches(items);
        items.forEach(item->item.put("reviewStatusDisplay",reviewDisplay(item)));
        return Map.of("items",items,"total",total,"limit",limit,"offset",offset);
    }
    private static String orderBy(Map<String,?> criteria){
        String direction=text(first(criteria.get("differenceCountOrder"))).trim().toUpperCase(Locale.ROOT);
        if(direction.isEmpty())return "i.id DESC";
        if(!Set.of("ASC","DESC").contains(direction))throw new IllegalArgumentException("差异笔数排序只支持ASC或DESC");
        return "i.difference_count "+direction+", i.id DESC";
    }
    private void addOccurrenceBatches(List<Map<String,Object>> items){
        if(items.isEmpty())return;
        var byId=new LinkedHashMap<Long,SortedSet<String>>();
        for(var item:items){var batches=new TreeSet<String>(Comparator.reverseOrder());batches.add(text(item.get("batchNo")));byId.put(((Number)item.get("id")).longValue(),batches);}
        String placeholders=String.join(",",Collections.nCopies(byId.size(),"?"));
        jdbc.query("SELECT issue_id,batch_no FROM dii_replay_database_issue_history WHERE import_event=1 AND incoming_snapshot IS NOT NULL AND issue_id IN ("+placeholders+")",rs->{
            byId.get(rs.getLong("issue_id")).add(text(rs.getString("batch_no")));
        },byId.keySet().toArray());
        for(var item:items)item.put("occurrenceBatches",List.copyOf(byId.get(((Number)item.get("id")).longValue())));
    }
    public Map<String,Object> filterOptions(String field,Map<String,?> criteria){
        var filter=HEADER_FILTERS.stream().filter(candidate->candidate.field().equals(field)).findFirst()
                .orElseThrow(()->new IllegalArgumentException("不支持的筛选字段"));
        var scoped=new LinkedHashMap<String,Object>(criteria);scoped.remove("keyword");
        var where=where(scoped,field);
        String keyword=text(first(criteria.get("keyword")));
        if(field.equals("batchNo"))return occurrenceOptions(where,keyword);
        var sql=new StringBuilder(where.sql());var args=new ArrayList<>(where.args());
        boolean table=field.equals("tableName");
        if(!keyword.isBlank()&&!table) {
            sql.append(" AND LOWER(").append(filter.valueSql()).append(") LIKE ? ESCAPE '!'");
            args.add(like(keyword.toLowerCase(Locale.ROOT)));
        }
        String tableComments=table?",GROUP_CONCAT(DISTINCT NULLIF(i.table_comment,'') ORDER BY NULLIF(i.table_comment,'') SEPARATOR '、') AS table_comments":"";
        String grouped="SELECT "+filter.valueSql()+" AS candidate_value,COUNT(*) AS issue_count"+tableComments+issueFrom()+sql+" GROUP BY "+filter.valueSql();
        if(!keyword.isBlank()&&table){
            grouped+=" HAVING MAX(CASE WHEN LOWER("+filter.valueSql()+") LIKE ? ESCAPE '!' OR LOWER(COALESCE(i.table_comment,'')) LIKE ? ESCAPE '!' THEN 1 ELSE 0 END)=1";
            String search=like(keyword.toLowerCase(Locale.ROOT));args.add(search);args.add(search);
        }
        var totals=jdbc.queryForMap("SELECT COUNT(*) AS candidate_count,COALESCE(SUM(issue_count),0) AS matched_count FROM ("+grouped+") candidates",args.toArray());
        args.add(MAX_FILTER_CANDIDATES);
        var items=jdbc.query(grouped+" ORDER BY candidate_value LIMIT ?",(rs,n)->{
            var item=new LinkedHashMap<String,Object>();String value=rs.getString("candidate_value");item.put("value",value);item.put("count",rs.getLong("issue_count"));
            if(table){String comments=text(rs.getString("table_comments"));item.put("label",value+(comments.isEmpty()?"":"\n"+comments));}return item;
        },args.toArray());
        return candidates(items,totals);
    }
    private Map<String,Object> occurrenceOptions(QueryWhere where,String keyword){
        var args=new ArrayList<>(where.args());
        String scoped="SELECT i.id AS issue_row_id,occurrence.batch_no AS candidate_value"+issueFrom()+" JOIN ("+OCCURRENCES_SQL+") occurrence ON occurrence.issue_row_id=i.id"+where.sql();
        if(!keyword.isBlank()){scoped+=" AND LOWER(occurrence.batch_no) LIKE ? ESCAPE '!'";args.add(like(keyword.toLowerCase(Locale.ROOT)));}
        var totals=jdbc.queryForMap("SELECT COUNT(DISTINCT candidate_value) AS candidate_count,COUNT(DISTINCT issue_row_id) AS matched_count FROM ("+scoped+") candidates",args.toArray());
        args.add(MAX_FILTER_CANDIDATES);
        var items=jdbc.query("SELECT candidate_value,COUNT(DISTINCT issue_row_id) AS issue_count FROM ("+scoped+") candidates GROUP BY candidate_value ORDER BY candidate_value DESC LIMIT ?",
                (rs,n)->Map.<String,Object>of("value",rs.getString("candidate_value"),"count",rs.getLong("issue_count")),args.toArray());
        return candidates(items,totals);
    }
    private Map<String,Object> candidates(List<? extends Map<String,Object>> items,Map<String,Object> totals){
        long candidateCount=((Number)totals.get("candidate_count")).longValue(),matchedIssueCount=((Number)totals.get("matched_count")).longValue();
        return Map.of("items",items,"candidateCount",candidateCount,"matchedIssueCount",matchedIssueCount,"truncated",candidateCount>MAX_FILTER_CANDIDATES);
    }
    private QueryWhere where(Map<String,?> criteria,String excludedField){
        var where=new StringBuilder(" WHERE "+VISIBLE_ISSUE_SQL);var args=new ArrayList<Object>();
        for(var filter:HEADER_FILTERS) {
            if(filter.field().equals(excludedField))continue;
            var values=selected(criteria.get(filter.parameter()));
            if(values.isEmpty())continue;
            if(filter.field().equals("batchNo")){
                String placeholders=String.join(",",Collections.nCopies(values.size(),"?"));
                where.append(" AND (i.batch_no IN (").append(placeholders).append(") OR EXISTS (SELECT 1 FROM dii_replay_database_issue_history occurrence_filter WHERE occurrence_filter.issue_id=i.id AND occurrence_filter.import_event=1 AND occurrence_filter.incoming_snapshot IS NOT NULL AND occurrence_filter.batch_no IN (").append(placeholders).append(")))");
                args.addAll(values);args.addAll(values);continue;
            }
            where.append(" AND ").append(filter.numeric()?filter.columnSql():filter.valueSql()).append(" IN (")
                    .append(String.join(",",Collections.nCopies(values.size(),"?"))).append(")");
            for(String value:values) {
                if(filter.numeric()) {
                    try {long count=Long.parseLong(value);if(count<0)throw new NumberFormatException();args.add(count);}
                    catch(NumberFormatException e){throw new IllegalArgumentException("差异数筛选值不是有效的非负整数");}
                } else args.add(value);
            }
        }
        var columns=Map.of("domain","domain_name","issueLevel","issue_level","issueStatus","issue_status","issueType","issue_type","batchNo","batch_no");
        columns.forEach((key,col)->{if(key.equals(excludedField))return;String value=text(first(criteria.get(key)));if(!value.isBlank()){where.append(" AND ").append(key.equals("domain")?DOMAIN_SQL:"i."+col).append("=?");args.add(value);}});
        for(String key:List.of("keyword","owner",TECHNOLOGY_OWNER_FIELD)){
            if(key.equals(excludedField))continue;
            String value=text(first(criteria.get(key)));if(value.isBlank())continue;
            String escaped=like(key.equals(TECHNOLOGY_OWNER_FIELD)?value.toLowerCase(Locale.ROOT):value);
            if(key.equals("owner")){where.append(" AND ").append(OWNER_SQL).append(" LIKE ? ESCAPE '!'");args.add(escaped);}
            else if(key.equals(TECHNOLOGY_OWNER_FIELD)){
                where.append(" AND LOWER(").append(TECHNOLOGY_OWNER_SQL).append(") LIKE ? ESCAPE '!'");
                args.add(escaped);
            }
            else{where.append(" AND (i.issue_id LIKE ? ESCAPE '!' OR i.table_name LIKE ? ESCAPE '!' OR i.table_comment LIKE ? ESCAPE '!')");args.addAll(List.of(escaped,escaped,escaped));}
        }
        return new QueryWhere(where.toString(),args);
    }
    private static Object first(Object value){return value instanceof Collection<?> values?values.stream().findFirst().orElse(null):value;}
    private static List<String> selected(Object raw){
        if(raw==null)return List.of();
        Collection<?> values=raw instanceof Collection<?> collection?collection:List.of(raw);
        if(values.size()>MAX_FILTER_CANDIDATES)throw new IllegalArgumentException("单个字段最多选择500个筛选值");
        var result=new LinkedHashSet<String>();
        for(Object value:values){String selected=text(value);if(selected.length()>1024)throw new IllegalArgumentException("筛选值不能超过1024个字符");result.add(selected);}
        return new ArrayList<>(result);
    }
    private static String like(String value){
        if(value.length()>256)throw new IllegalArgumentException("查询条件不能超过256个字符");
        return "%"+value.replace("!","!!").replace("%","!%").replace("_","!_")+"%";
    }
    public List<String> distinct(String column){
        String expression=switch(column){case "domain_name"->DOMAIN_SQL;case "owner_display"->OWNER_SQL;case "batch_no"->"i.batch_no";default->throw new IllegalArgumentException();};
        return jdbc.queryForList("SELECT DISTINCT "+expression+" AS candidate_value"+issueFrom()+" WHERE "+VISIBLE_ISSUE_SQL+" AND TRIM(COALESCE("+expression+",''))<>'' ORDER BY candidate_value",String.class);
    }

    private String issueFrom() {
        Boolean hasBoundIssues = jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM dii_replay_database_issue issue_row
                                 JOIN dii_replay_database_issue_batch issue_batch ON issue_batch.batch_no=issue_row.batch_no
                                WHERE issue_batch.registration_version_id IS NOT NULL)
                """, Boolean.class);
        String unboundSource = UNBOUND_SOURCE_SQL.formatted(hasRegistrationVersionTable() ? HISTORICAL_ALIAS_SQL : "");
        boolean bound = Boolean.TRUE.equals(hasBoundIssues);
        String source = bound ? ISSUE_SOURCE_SQL.formatted(FROZEN_SOURCE_SQL, unboundSource) : unboundSource;
        return " FROM dii_replay_database_issue i "
                + LATEST_BATCH_JOIN
                + (bound ? "LEFT JOIN dii_replay_database_issue_batch binding ON binding.batch_no=i.batch_no " : "")
                + "LEFT JOIN dii_replay_database_table_person registration ON registration.table_name=LOWER("
                + source + ")";
    }
    public Map<String, String> metadata(String comparisonCode) {
        return metadata(new TableIdentity(comparisonCode));
    }

    /** Current SQL names and historical aliases require a selected registration version on import. */
    public Set<String> customSqlComparisonCodes(Collection<String> comparisonCodes) {
        List<String> codes = comparisonCodes.stream().map(code -> new TableIdentity(code).tableName())
                .distinct().toList();
        if (codes.isEmpty()) {
            return Set.of();
        }
        Set<String> result = new LinkedHashSet<>(jdbc.queryForList(
                "SELECT LOWER(table_name) FROM dii_replay_db_compare_registration WHERE (registration_type='CUSTOM_SQL' "
                        + "OR (NULLIF(TRIM(source_table_name),'') IS NOT NULL AND LOWER(TRIM(source_table_name))<>LOWER(TRIM(table_name)))) "
                        + "AND LOWER(table_name) IN (" + String.join(",", Collections.nCopies(codes.size(), "?")) + ")",
                String.class, codes.toArray()));
        result.addAll(historicalSqlAliasCodes(codes));
        return result;
    }

    private Set<String> customSqlAliasCodes(Collection<String> comparisonCodes) {
        List<String> codes = comparisonCodes.stream().map(code -> new TableIdentity(code).tableName())
                .distinct().toList();
        if (codes.isEmpty()) {
            return Set.of();
        }
        Set<String> result = new LinkedHashSet<>(jdbc.queryForList(
                "SELECT LOWER(table_name) FROM dii_replay_db_compare_registration WHERE (registration_type='CUSTOM_SQL' OR NULLIF(TRIM(source_table_name),'') IS NOT NULL) "
                        + "AND LOWER(table_name) IN (" + String.join(",", Collections.nCopies(codes.size(), "?")) + ") "
                        + "AND LOWER(TRIM(COALESCE(source_table_name,'')))<>LOWER(TRIM(table_name))",
                String.class, codes.toArray()));
        result.addAll(historicalSqlAliasCodes(codes));
        return result;
    }

    private Set<String> historicalSqlAliasCodes(List<String> codes) {
        if (!hasRegistrationVersionTable()) {
            return Set.of();
        }
        return new LinkedHashSet<>(jdbc.queryForList(
                "SELECT LOWER(table_name) FROM dii_replay_db_compare_version_table WHERE (registration_type='CUSTOM_SQL' OR NULLIF(TRIM(source_table_name),'') IS NOT NULL) "
                        + "AND LOWER(table_name) IN (" + String.join(",", Collections.nCopies(codes.size(), "?")) + ") "
                        + "AND LOWER(TRIM(COALESCE(source_table_name,'')))<>LOWER(TRIM(table_name))",
                String.class, codes.toArray()));
    }

    /** Legacy unbound issues remain usable before the optional registration-version tables are installed. */
    private boolean hasRegistrationVersionTable() {
        return Boolean.TRUE.equals(jdbc.execute((ConnectionCallback<Boolean>) connection -> {
            DatabaseMetaData metadata = connection.getMetaData();
            String tableName = "dii_replay_db_compare_version_table";
            String pattern = metadata.storesUpperCaseIdentifiers() ? tableName.toUpperCase(Locale.ROOT) : tableName;
            try (ResultSet tables = metadata.getTables(connection.getCatalog(), connection.getSchema(), pattern, null)) {
                while (tables.next()) {
                    if (tableName.equalsIgnoreCase(tables.getString("TABLE_NAME"))) {
                        return true;
                    }
                }
                return false;
            }
        }));
    }

    /** Import already has a selected version before the new batch binding is persisted. */
    public Map<String, String> metadata(String comparisonCode, Long registrationVersionId) {
        if (registrationVersionId == null) {
            return metadata(comparisonCode);
        }
        String code = new TableIdentity(comparisonCode).tableName();
        return metadata(versionSources(registrationVersionId, Set.of(code)).get(code));
    }

    public Map<String, String> metadata(TableIdentity identity) {
        return metadata(sourceTables(List.of(identity)).get(identity));
    }

    private Map<String, String> metadata(ResolvedSource source) {
        if (source == null) {
            return Map.of();
        }
        SourcePersonnel person = personnel(Set.of(source.tableName())).get(source.tableName());
        if (person == null) return Map.of();
        return Map.of("tableComment", source.displayName() == null ? person.tableComment() : source.displayName(),
                "domain", person.domain(), "owner", person.owner(),
                "sourceTableName", source.tableName(), "configurationName", configurationName(source));
    }

    public Map<TableIdentity, com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareConfigurationIdentity> configurationIdentities(Collection<TableIdentity> tables) {
        var result = new LinkedHashMap<TableIdentity, com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareConfigurationIdentity>();
        sourceTables(tables).forEach((key, source) -> result.put(key,
                new com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareConfigurationIdentity(source.tableName(), configurationName(source))));
        return result;
    }

    public Map<String, com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareConfigurationIdentity> configurationIdentities(Collection<String> codes, Long versionId) {
        var result = new LinkedHashMap<String, com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareConfigurationIdentity>();
        if (versionId == null) {
            configurationIdentities(codes.stream().map(TableIdentity::new).toList())
                    .forEach((key, identity) -> result.put(key.tableName(), identity));
        } else {
            versionSources(versionId, codes).forEach((code, source) -> result.put(code,
                    new com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareConfigurationIdentity(source.tableName(), configurationName(source))));
        }
        return result;
    }

    private static String configurationName(ResolvedSource source) {
        return text(source.configurationName()).isBlank() ? "默认配置" : text(source.configurationName());
    }

    public List<TechnologyOwnerRegistration> technologyOwners(Collection<TableIdentity> tables) {
        Map<TableIdentity, ResolvedSource> sources = sourceTables(tables);
        Map<String, SourcePersonnel> people = personnel(sources.values().stream().map(ResolvedSource::tableName).toList());
        List<TechnologyOwnerRegistration> result = new ArrayList<>();
        for (var entry : sources.entrySet()) {
            SourcePersonnel person = people.get(entry.getValue().tableName());
            if (person != null) {
                String comment = entry.getValue().displayName() == null ? person.tableComment() : entry.getValue().displayName();
                result.add(new TechnologyOwnerRegistration(entry.getKey(), person.identity(), person.name(),
                        person.domain(), person.owner(), comment, person.developerUsernames()));
            }
        }
        return result;
    }

    private Map<TableIdentity, ResolvedSource> sourceTables(Collection<TableIdentity> tables) {
        if (tables.isEmpty()) {
            return Map.of();
        }
        Set<String> batches = new LinkedHashSet<>();
        tables.stream().map(TableIdentity::batchNo).filter(batch -> !batch.isBlank()).forEach(batches::add);
        Map<String, Long> versions = new HashMap<>();
        if (!batches.isEmpty()) {
            jdbc.query("SELECT batch_no,registration_version_id FROM dii_replay_database_issue_batch WHERE batch_no IN ("
                            + String.join(",", Collections.nCopies(batches.size(), "?")) + ") AND registration_version_id IS NOT NULL",
                    (org.springframework.jdbc.core.RowCallbackHandler) row ->
                            versions.put(row.getString("batch_no"), row.getLong("registration_version_id")), batches.toArray());
        }
        Map<Long, List<TableIdentity>> bound = new LinkedHashMap<>();
        List<TableIdentity> unbound = new ArrayList<>();
        for (TableIdentity identity : new LinkedHashSet<>(tables)) {
            Long version = versions.get(identity.batchNo());
            if (version == null) {
                unbound.add(identity);
            } else {
                bound.computeIfAbsent(version, ignored -> new ArrayList<>()).add(identity);
            }
        }
        Map<TableIdentity, ResolvedSource> result = new LinkedHashMap<>();
        for (var entry : bound.entrySet()) {
            Map<String, ResolvedSource> sources = versionSources(entry.getKey(),
                    entry.getValue().stream().map(TableIdentity::tableName).toList());
            entry.getValue().stream().filter(identity -> sources.containsKey(identity.tableName()))
                    .forEach(identity -> result.put(identity, sources.get(identity.tableName())));
        }
        if (!unbound.isEmpty()) {
            List<String> codes = unbound.stream().map(TableIdentity::tableName).distinct().toList();
            Set<String> sqlAliases = customSqlAliasCodes(codes);
            Map<String, String> names = new HashMap<>();
            jdbc.query("SELECT LOWER(table_name) AS code,MIN(configuration_name) AS configuration_name "
                    + "FROM dii_replay_db_compare_registration WHERE LOWER(table_name) IN ("
                    + String.join(",", Collections.nCopies(codes.size(), "?")) + ") GROUP BY LOWER(table_name) HAVING COUNT(*)=1",
                    (org.springframework.jdbc.core.RowCallbackHandler) row -> names.put(row.getString("code"), row.getString("configuration_name")), codes.toArray());
            unbound.stream().filter(identity -> !sqlAliases.contains(identity.tableName()))
                    .forEach(identity -> result.put(identity, new ResolvedSource(identity.tableName(), null, names.get(identity.tableName()))));
        }
        return result;
    }

    private Map<String, ResolvedSource> versionSources(long versionId, Collection<String> comparisonCodes) {
        Map<String, ResolvedSource> result = new LinkedHashMap<>();
        if (comparisonCodes.isEmpty()) {
            return result;
        }
        List<String> codes = comparisonCodes.stream().distinct().toList();
        List<Object> arguments = new ArrayList<>();
        arguments.add(versionId);
        arguments.addAll(codes);
        String sql = "SELECT LOWER(snapshot.table_name) AS comparison_code,COUNT(*) AS matching_items,MAX("
                + FROZEN_SOURCE_SQL + ") AS source_table_name,"
                + "MAX(CASE WHEN snapshot.registration_type='CUSTOM_SQL' THEN snapshot.table_comment END) AS display_name,MAX(snapshot.configuration_name) AS configuration_name "
                + "FROM dii_replay_db_compare_version_table snapshot "
                + "JOIN dii_replay_db_compare_version snapshot_version ON snapshot_version.id=snapshot.version_id "
                + "WHERE snapshot.version_id=? AND LOWER(snapshot.table_name) IN ("
                + String.join(",", Collections.nCopies(codes.size(), "?")) + ") GROUP BY LOWER(snapshot.table_name)";
        jdbc.query(sql, (org.springframework.jdbc.core.RowCallbackHandler) row -> {
            String source = text(row.getString("source_table_name")).trim().toLowerCase(Locale.ROOT);
            if (row.getLong("matching_items") == 1 && !source.isBlank()) {
                result.put(row.getString("comparison_code"), new ResolvedSource(source, row.getString("display_name"), row.getString("configuration_name")));
            }
        }, arguments.toArray());
        return result;
    }

    private Map<String, SourcePersonnel> personnel(Collection<String> sourceTables) {
        Map<String, SourcePersonnel> result = new HashMap<>();
        List<String> sources = sourceTables.stream().distinct().toList();
        if (sources.isEmpty()) {
            return result;
        }
        String sql = "SELECT table_name,domain_name,COALESCE(NULLIF(TRIM(technology_owner_usernames),''),technology_owner_emp_nos) "
                + "AS technology_owner_identity,technology_owner_display,developer_display,developer_usernames,table_comment "
                + "FROM dii_replay_database_table_person WHERE table_name IN ("
                + String.join(",", Collections.nCopies(sources.size(), "?")) + ")";
        jdbc.query(sql, (org.springframework.jdbc.core.RowCallbackHandler) row -> result.put(row.getString("table_name"),
                new SourcePersonnel(text(row.getString("technology_owner_identity")), text(row.getString("technology_owner_display")),
                        text(row.getString("domain_name")), text(row.getString("developer_display")),
                        text(row.getString("developer_usernames")), text(row.getString("table_comment")))), sources.toArray());
        return result;
    }

    public void checkTableDates(Set<String> tables,java.time.LocalDate date){
        for(String table:tables){var dates=jdbc.queryForList("SELECT batch_date FROM dii_replay_database_issue_table_state WHERE table_name=?",java.sql.Date.class,table);
            if(!dates.isEmpty()&&dates.get(0).toLocalDate().isAfter(date))throw new IllegalArgumentException("当前表已有更新批次，不允许倒序导入："+table);}
    }
    public void updateTableDates(Set<String> tables,String batch){
        for(String table:tables){jdbc.update("DELETE FROM dii_replay_database_issue_table_state WHERE table_name=?",table);jdbc.update("INSERT INTO dii_replay_database_issue_table_state(table_name,batch_date,batch_no) VALUES (?,?,?)",table,java.sql.Date.valueOf(ReplayDatabaseIssueExcelParser.batchDate(batch)),batch);}
    }
    public void batch(String batch,String filename,String at,String username,String name,int input,int created,int updated,int repaired){
        batch(batch, filename, at, username, name, input, created, updated, repaired, null);
    }
    public void batch(String batch, String filename, String at, String username, String name,
                      int input, int created, int updated, int repaired, Long registrationVersionId) {
        jdbc.update("""
                INSERT INTO dii_replay_database_issue_batch
                    (batch_no,batch_date,filename,imported_at,operator_username,operator_name,
                     input_rows,created_rows,updated_rows,auto_repaired_rows,registration_version_id)
                VALUES (?,?,?,?,?,?,?,?,?,?,?)
                ON DUPLICATE KEY UPDATE batch_date=VALUES(batch_date),filename=VALUES(filename),
                    imported_at=VALUES(imported_at),operator_username=VALUES(operator_username),
                    operator_name=VALUES(operator_name),input_rows=VALUES(input_rows),
                    created_rows=VALUES(created_rows),updated_rows=VALUES(updated_rows),
                    auto_repaired_rows=VALUES(auto_repaired_rows),
                    registration_version_id=COALESCE(registration_version_id,VALUES(registration_version_id))
                """, batch, java.sql.Date.valueOf(ReplayDatabaseIssueExcelParser.batchDate(batch)), filename,
                Timestamp.valueOf(at), username, name, input, created, updated, repaired, registrationVersionId);
    }
    public Long batchRegistrationVersionId(String batchNo) {
        return batchRegistrationVersionId(batchNo, false);
    }
    public Long lockBatchRegistrationVersionId(String batchNo) {
        return batchRegistrationVersionId(batchNo, true);
    }
    private Long batchRegistrationVersionId(String batchNo, boolean lock) {
        var rows = jdbc.query("SELECT registration_version_id FROM dii_replay_database_issue_batch WHERE batch_no=?"
                        + (lock ? " FOR UPDATE" : ""),
                (rs, index) -> rs.getObject("registration_version_id", Long.class), batchNo);
        return rows.isEmpty() ? null : rows.get(0);
    }
    public RegistrationVersion registrationVersion(String versionNo) {
        var rows = jdbc.query("SELECT id,version_no,generated_at,generated_name,table_count,field_count "
                        + "FROM dii_replay_db_compare_version WHERE version_no=?", this::mapRegistrationVersion, versionNo);
        return rows.isEmpty() ? null : rows.get(0);
    }
    public RegistrationVersion registrationVersion(long versionId) {
        var rows = jdbc.query("SELECT id,version_no,generated_at,generated_name,table_count,field_count "
                        + "FROM dii_replay_db_compare_version WHERE id=?", this::mapRegistrationVersion, versionId);
        return rows.isEmpty() ? null : rows.get(0);
    }
    private RegistrationVersion mapRegistrationVersion(ResultSet rs, int index) throws SQLException {
        return new RegistrationVersion(rs.getLong("id"), rs.getString("version_no"),
                rs.getTimestamp("generated_at").toLocalDateTime(), rs.getString("generated_name"),
                rs.getInt("table_count"), rs.getInt("field_count"));
    }
    public Map<String, Long> registrationVersionTableCounts(long versionId, Set<String> tableNames) {
        Map<String, Long> result = new LinkedHashMap<>();
        List<String> tables = new ArrayList<>(tableNames);
        for (int start = 0; start < tables.size(); start += 200) {
            List<String> selected = tables.subList(start, Math.min(start + 200, tables.size()));
            List<Object> arguments = new ArrayList<>();
            arguments.add(versionId);
            arguments.addAll(selected);
            String sql = "SELECT LOWER(table_name) AS table_name,COUNT(*) AS matches "
                    + "FROM dii_replay_db_compare_version_table WHERE version_id=? AND LOWER(table_name) IN ("
                    + String.join(",", Collections.nCopies(selected.size(), "?")) + ") GROUP BY LOWER(table_name)";
            jdbc.query(sql, (org.springframework.jdbc.core.RowCallbackHandler) rs ->
                    result.put(rs.getString("table_name"), rs.getLong("matches")), arguments.toArray());
        }
        return result;
    }
    public void history(Map<String,Object> before,Map<String,Object> after,Map<String,Object> incoming,String batch,String operation,String at,String username,String name,boolean importEvent){
        // A same-batch absence must preserve any earlier actual appearance used by occurrence filters.
        if(importEvent)jdbc.update("DELETE FROM dii_replay_database_issue_history WHERE issue_id=? AND batch_no=? AND import_event=1"+(incoming==null?" AND incoming_snapshot IS NULL":""),after.get("id"),batch);
        jdbc.update("INSERT INTO dii_replay_database_issue_history(issue_id,batch_no,operation_type,operation_at,operator_username,operator_name,import_event,before_snapshot,after_snapshot,incoming_snapshot) VALUES (?,?,?,?,?,?,?,?,?,?)",
                after.get("id"),batch,operation,Timestamp.valueOf(at),username,name,importEvent?1:0,before==null?null:encode(before),encode(after),incoming==null?null:encode(incoming));
    }
    public List<Map<String,Object>> history(long id){return jdbc.query("SELECT * FROM dii_replay_database_issue_history WHERE issue_id=? ORDER BY batch_no DESC,operation_at DESC,id DESC",(rs,n)->{
        Map<String,Object> r=new LinkedHashMap<>();r.put("id",rs.getLong("id"));r.put("batchNo",rs.getString("batch_no"));r.put("operationType",rs.getString("operation_type"));r.put("operationAt",rs.getTimestamp("operation_at").toLocalDateTime().toString().replace('T',' '));r.put("operatorUsername",rs.getString("operator_username"));r.put("operatorName",rs.getString("operator_name"));r.put("before",decode(rs.getString("before_snapshot")));r.put("after",decode(rs.getString("after_snapshot")));r.put("incoming",decode(rs.getString("incoming_snapshot")));return r;
    },id);}
    public Set<String> developerTables(String username, Collection<String> tables) {
        List<TableIdentity> identities = tables.stream().map(TableIdentity::new).toList();
        Set<String> result = new LinkedHashSet<>();
        developerComparisons(username, identities).forEach(identity -> result.add(identity.tableName()));
        return result;
    }

    public Set<TableIdentity> developerComparisons(String username, Collection<TableIdentity> comparisons) {
        Map<TableIdentity, ResolvedSource> sources = sourceTables(comparisons);
        Map<String, SourcePersonnel> people = personnel(sources.values().stream().map(ResolvedSource::tableName).toList());
        Set<TableIdentity> result = new LinkedHashSet<>();
        for (var entry : sources.entrySet()) {
            SourcePersonnel person = people.get(entry.getValue().tableName());
            if (person != null && Arrays.stream(person.developerUsernames().split("[、,，;；\\s]+"))
                    .anyMatch(username::equals)) {
                result.add(entry.getKey());
            }
        }
        return result;
    }
    public void insertPlanDateChange(long id,java.time.LocalDate date,com.axonlink.ai.replay.dto.ReplayIssueOperator actor,java.time.LocalDateTime at){
        jdbc.update("INSERT INTO dii_replay_database_issue_plan_date_change(replay_issue_id,planned_completion_date,operator_username,operator_real_name,changed_at) VALUES (?,?,?,?,?)",
                id,date==null?null:java.sql.Date.valueOf(date),actor.username(),actor.realName(),Timestamp.valueOf(at));
    }
    public List<Map<String,Object>> planDateChanges(long id){
        return jdbc.query("SELECT * FROM dii_replay_database_issue_plan_date_change WHERE replay_issue_id=? ORDER BY changed_at DESC,id DESC",(rs,n)->{
            var item=new LinkedHashMap<String,Object>();item.put("plannedCompletionDate",text(rs.getDate("planned_completion_date")));
            item.put("operatorUsername",rs.getString("operator_username"));item.put("operatorRealName",rs.getString("operator_real_name"));
            item.put("changedAt",rs.getTimestamp("changed_at").toLocalDateTime().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));return item;
        },id);
    }
    public String encode(Map<String,Object> r){try{return json.writeValueAsString(r);}catch(Exception e){throw new IllegalStateException("生成数据库问题快照失败",e);}}
    private Map<String,Object> decode(String s){try{return s==null?new LinkedHashMap<>():json.readValue(s,new TypeReference<LinkedHashMap<String,Object>>(){});}catch(Exception e){throw new IllegalStateException("读取数据库问题快照失败",e);}}
    private static int integer(Object v,int fallback){if(v==null||v.toString().isBlank())return fallback;try{return Integer.parseInt(v.toString());}catch(Exception e){throw new IllegalArgumentException("分页参数不是有效整数");}}
    public static String text(Object v){return v==null?"":v.toString();}
}
