package com.mt.fk.service;

import com.mt.fk.model.ColumnInfo;
import com.mt.fk.model.ForeignKeyInfo;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.stream.Collectors;

/**
 * Smart join detection — scoped ONLY to the tables the user provides.
 *
 * Unlike SchemaMetadataCache (which infers FKs globally across 2000+ tables
 * and can produce false positives), this service:
 *
 * 1. Takes the exact set of tables you care about
 * 2. For every pair, compares their columns directly
 * 3. A column on table A is considered a FK to table B if:
 * - Stripping 1-3 leading segments from the column name produces a
 * column name that exists in table B (e.g. inv_str_store_id → str_store_id)
 * - OR the column name contains a recognisable prefix of table B's name
 * 4. Returns only joins between the given tables — no noise from the rest of
 * the schema
 * 5. Builds the complete JOIN SQL
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SmartJoinService {

    private final SchemaMetadataCache cache;
    private final JdbcTemplate jdbc;
    private final javax.sql.DataSource dataSource;

    /** Detected SQL dialect — set once on first use */
    private volatile String sqlDialect = null;

    private String detectDialect() {
        if (sqlDialect != null)
            return sqlDialect;
        try (java.sql.Connection conn = dataSource.getConnection()) {
            String db = conn.getMetaData().getDatabaseProductName().toUpperCase();
            if (db.contains("ORACLE"))
                sqlDialect = "ORACLE";
            else if (db.contains("MICROSOFT") || db.contains("SQL SERVER"))
                sqlDialect = "SQLSERVER";
            else if (db.contains("POSTGRESQL"))
                sqlDialect = "POSTGRES";
            else
                sqlDialect = "MYSQL"; // default: LIMIT syntax
            log.info("Detected SQL dialect: {} (from: {})", sqlDialect, db);
        } catch (Exception e) {
            log.warn("Could not detect dialect, defaulting to MYSQL: {}", e.getMessage());
            sqlDialect = "MYSQL";
        }
        return sqlDialect;
    }

    private String applyLimit(String sql, int limit) {
        String dialect = detectDialect();
        String trimmed = sql.stripTrailing();
        return switch (dialect) {
            case "ORACLE" -> "SELECT * FROM (\n" + trimmed + "\n) WHERE ROWNUM <= " + limit;
            case "SQLSERVER" -> trimmed.replaceFirst("(?i)SELECT ", "SELECT TOP " + limit + " ");
            default -> trimmed + "\nLIMIT " + limit; // PostgreSQL, MySQL
        };
    }

    // ── Public response model ─────────────────────────────────────────────────

    public static class DetectedJoin {
        public String fromTable;
        public String fromColumn;
        public String toTable;
        public String toColumn;
        public String confidence; // EXACT | PREFIX_MATCH
        public String joinSql;

        DetectedJoin(String ft, String fc, String tt, String tc, String conf) {
            this.fromTable = ft;
            this.fromColumn = fc;
            this.toTable = tt;
            this.toColumn = tc;
            this.confidence = conf;
            this.joinSql = String.format("JOIN %s ON %s.%s = %s.%s", tt, ft, fc, tt, tc);
        }

        /** Return a copy with original-case names for SQL generation */
        DetectedJoin withOriginalCase(String ft, String fc, String tt, String tc) {
            DetectedJoin d = new DetectedJoin(ft, fc, tt, tc, this.confidence);
            d.joinSql = String.format("JOIN %s ON %s.%s = %s.%s", tt, ft, fc, tt, tc);
            return d;
        }
    }

    public static class JoinVariant {
        public String joinType; // INNER, LEFT, RIGHT, FULL_OUTER
        public String sql;
        public int rowCount;
        public List<Map<String, Object>> rows;
        public String error; // non-null if execution failed

        JoinVariant(String joinType, String sql) {
            this.joinType = joinType;
            this.sql = sql;
            this.rows = Collections.emptyList();
        }
    }

    public static class SmartJoinResult {
        public List<String> requestedTables;
        public List<String> notFoundInCache;
        public List<DetectedJoin> detectedJoins;
        public String generatedSql; // default INNER JOIN SQL
        public List<JoinVariant> joinVariants; // INNER / LEFT / RIGHT / FULL OUTER — each with SQL + data
        public List<String> diagnosis;
        public List<Map<String, Object>> sampleData; // kept for backward compat (= INNER rows)
    }

    // ── Main entry point ─────────────────────────────────────────────────────

    public SmartJoinResult analyzeAndJoin(List<String> tables, int limit, boolean executeSql) {
        List<String> upper = tables.stream().map(String::toUpperCase).collect(Collectors.toList());

        SmartJoinResult result = new SmartJoinResult();
        result.requestedTables = upper;
        result.diagnosis = new ArrayList<>();

        // 1. Validate tables
        result.notFoundInCache = upper.stream()
                .filter(t -> !cache.tableExists(t))
                .collect(Collectors.toList());
        if (!result.notFoundInCache.isEmpty()) {
            result.diagnosis.add("⚠ Tables not found in cache: " + result.notFoundInCache);
        }

        List<String> validTables = upper.stream()
                .filter(cache::tableExists)
                .collect(Collectors.toList());

        // 2. Load columns for each valid table
        Map<String, List<String>> tableColumns = new LinkedHashMap<>();
        for (String t : validTables) {
            List<String> cols = cache.getColumns(t).stream()
                    .map(c -> c.getColumnName().toUpperCase())
                    .collect(Collectors.toList());
            tableColumns.put(t, cols);
            result.diagnosis.add(String.format("  %s: %d columns loaded", t, cols.size()));
        }

        // 3. Detect joins between every pair
        result.detectedJoins = new ArrayList<>();
        Set<String> seenPairs = new HashSet<>();

        for (int i = 0; i < validTables.size(); i++) {
            for (int j = 0; j < validTables.size(); j++) {
                if (i == j)
                    continue;
                String tableA = validTables.get(i);
                String tableB = validTables.get(j);
                String pairKey = tableA.compareTo(tableB) < 0
                        ? tableA + "|" + tableB
                        : tableB + "|" + tableA;
                if (seenPairs.contains(pairKey))
                    continue;
                seenPairs.add(pairKey);

                Optional<DetectedJoin> join = detectJoin(tableA, tableColumns.get(tableA),
                        tableB, tableColumns.get(tableB));
                join.ifPresent(result.detectedJoins::add);
            }
        }

        // 4. Build SQL variants for each join type
        if (result.detectedJoins.isEmpty()) {
            result.generatedSql = "";
            result.joinVariants = Collections.emptyList();
            result.sampleData = Collections.emptyList();
            result.diagnosis.add("");
            result.diagnosis.add("❌ No joins detected between the provided tables.");
            result.diagnosis.add("   Possible reasons:");
            result.diagnosis.add("   - These tables have no shared column name patterns");
            result.diagnosis.add("   - Column names don't follow the <prefix>_<target_col> convention");
            result.diagnosis.add("   - Tables belong to different modules with unrelated column naming");
            for (String t : validTables) {
                List<String> fkCols = tableColumns.getOrDefault(t, List.of()).stream()
                        .filter(c -> c.endsWith("_ID") || c.endsWith("_CODE") || c.endsWith("_NO"))
                        .collect(Collectors.toList());
                result.diagnosis.add(String.format("   %s FK-candidate columns: %s", t, fkCols));
            }
            return result;
        }

        result.diagnosis.add("");
        result.diagnosis.add("✅ Found " + result.detectedJoins.size() + " join(s) between the tables.");

        // Build SQL for each join type
        List<String> joinTypes = List.of("INNER", "LEFT", "RIGHT", "FULL OUTER");
        result.joinVariants = new ArrayList<>();
        for (String jt : joinTypes) {
            String sql = buildSql(validTables, result.detectedJoins, limit, jt);
            JoinVariant variant = new JoinVariant(jt, sql);
            if (executeSql && !sql.isBlank()) {
                try {
                    variant.rows = jdbc.queryForList(sql);
                    variant.rowCount = variant.rows.size();
                } catch (Exception e) {
                    variant.error = e.getMessage();
                    variant.rowCount = 0;
                    log.warn("Smart join [{}] failed: {}", jt, e.getMessage());
                }
            }
            result.joinVariants.add(variant);
        }

        // Default generatedSql = INNER JOIN (first variant)
        result.generatedSql = result.joinVariants.get(0).sql;
        result.sampleData = result.joinVariants.get(0).rows;

        return result;
    }

    // ── Core detection logic ─────────────────────────────────────────────────

    /**
     * Builds a type-safe ON clause for a join condition.
     * If the two columns have incompatible types (e.g. VARCHAR vs BIGINT),
     * wraps the VARCHAR side in CAST(... AS BIGINT) so PostgreSQL doesn't reject
     * it.
     *
     * Type compatibility rules (PostgreSQL):
     * numeric types (int2/int4/int8/bigint/serial/numeric) vs varchar/text → CAST
     * varchar to BIGINT
     * Everything else → no cast needed (or same type)
     */
    private String buildJoinCondition(String leftTable, String leftCol,
            String rightTable, String rightCol) {
        String leftType = getColumnType(leftTable, leftCol);
        String rightType = getColumnType(rightTable, rightCol);

        String lt = cache.originalName(leftTable);
        String rt = cache.originalName(rightTable);
        String lc = cache.originalColumnName(leftTable, leftCol);
        String rc = cache.originalColumnName(rightTable, rightCol);

        String leftExpr = lt + "." + lc;
        String rightExpr = rt + "." + rc;

        if (!leftType.equals("UNKNOWN") && !rightType.equals("UNKNOWN")
                && !isTypeCompatible(leftType, rightType)) {
            // Cast whichever side is a string type to match the numeric side
            String targetType = isNumericType(leftType) ? pgNumericType(leftType)
                    : isNumericType(rightType) ? pgNumericType(rightType)
                            : null;
            if (targetType != null) {
                if (isStringType(leftType))
                    leftExpr = "CAST(" + leftExpr + " AS " + targetType + ")";
                if (isStringType(rightType))
                    rightExpr = "CAST(" + rightExpr + " AS " + targetType + ")";
            }
        }
        return leftExpr + " = " + rightExpr;
    }

    private String getColumnType(String table, String colName) {
        return cache.getColumns(table).stream()
                .filter(c -> c.getColumnName().equalsIgnoreCase(colName))
                .map(c -> c.getDataType() == null ? "UNKNOWN" : c.getDataType().toUpperCase())
                .findFirst().orElse("UNKNOWN");
    }

    private boolean isNumericType(String t) {
        return t.matches(
                "(INT|INT2|INT4|INT8|INT16|BIGINT|SMALLINT|INTEGER|SERIAL|BIGSERIAL|NUMERIC|NUMBER|DECIMAL|FLOAT|FLOAT4|FLOAT8|DOUBLE.*)");
    }

    private boolean isStringType(String t) {
        return t.matches("(VARCHAR|VARCHAR2|CHAR|BPCHAR|TEXT|NVARCHAR|NCHAR|CHARACTER.*)");
    }

    private boolean isTypeCompatible(String a, String b) {
        if (a.equals(b))
            return true;
        if (isNumericType(a) && isNumericType(b))
            return true;
        if (isStringType(a) && isStringType(b))
            return true;
        return false;
    }

    private String pgNumericType(String dbType) {
        return switch (dbType) {
            case "INT2", "SMALLINT" -> "SMALLINT";
            case "INT4", "INTEGER", "INT" -> "INTEGER";
            case "INT8", "BIGINT", "SERIAL",
                    "BIGSERIAL", "INT16" ->
                "BIGINT";
            case "NUMERIC", "NUMBER",
                    "DECIMAL" ->
                "NUMERIC";
            default -> "BIGINT"; // safe default for IDs
        };
    }

    /**
     * Tries to find a join condition between tableA and tableB by comparing
     * their column lists directly.
     *
     * Strategy — for each column in tableA:
     * Strip 1, 2, 3 leading underscore-segments.
     * If the result exists as a column in tableB → join found.
     *
     * Example:
     * tableA=TL_MM_ITEM_INVENTORY, col=itin_str_store_id
     * strip 1 → str_store_id → exists in TM_MM_STORE ✅
     * Join: TL_MM_ITEM_INVENTORY.itin_str_store_id = TM_MM_STORE.str_store_id
     */
    private Optional<DetectedJoin> detectJoin(String tableA, List<String> colsA,
            String tableB, List<String> colsB) {
        Set<String> colsBSet = new HashSet<>(colsB);

        // Pass 1: strip prefix from A's columns, check against B's columns
        for (String colA : colsA) {
            if (!isFkCandidate(colA))
                continue;
            String[] parts = colA.split("_");
            for (int skip = 1; skip < Math.min(parts.length, 4); skip++) {
                String suffix = joinParts(parts, skip);
                if (suffix.length() < 6)
                    continue;
                if (colsBSet.contains(suffix)) {
                    log.info("Detected join: {}.{} → {}.{} [A→B strip={}]",
                            tableA, colA, tableB, suffix, skip);
                    return Optional.of(new DetectedJoin(tableA, colA, tableB, suffix, "EXACT"));
                }
            }
        }

        // Pass 2: strip prefix from B's columns, check against A's columns (reverse)
        Set<String> colsASet = new HashSet<>(colsA);
        for (String colB : colsB) {
            if (!isFkCandidate(colB))
                continue;
            String[] parts = colB.split("_");
            for (int skip = 1; skip < Math.min(parts.length, 4); skip++) {
                String suffix = joinParts(parts, skip);
                if (suffix.length() < 6)
                    continue;
                if (colsASet.contains(suffix)) {
                    log.info("Detected join: {}.{} → {}.{} [B→A strip={}]",
                            tableB, colB, tableA, suffix, skip);
                    return Optional.of(new DetectedJoin(tableB, colB, tableA, suffix, "EXACT"));
                }
            }
        }

        return Optional.empty();
    }

    private boolean isFkCandidate(String col) {
        return col.endsWith("_ID") || col.endsWith("_CODE") ||
                col.endsWith("_NO") || col.endsWith("_NUM") ||
                col.endsWith("_KEY") || col.endsWith("_REF");
    }

    private String joinParts(String[] parts, int from) {
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < parts.length; i++) {
            if (i > from)
                sb.append("_");
            sb.append(parts[i]);
        }
        return sb.toString();
    }

    // ── SQL builder ──────────────────────────────────────────────────────────

    /**
     * Builds a SELECT * FROM base JOIN ... query covering all detected joins.
     * Uses a greedy spanning: start from the table with most connections,
     * then JOIN each other table to it via the detected join condition.
     */
    /**
     * Builds a complete JOIN SQL for the given join type.
     * joinType: "INNER", "LEFT", "RIGHT", "FULL OUTER"
     */
    private String buildSql(List<String> tables, List<DetectedJoin> joins, int limit, String joinType) {
        if (tables.isEmpty())
            return "";
        String jt = joinType.toUpperCase().trim(); // e.g. "LEFT JOIN"
        String joinKeyword = jt + " JOIN";

        // Use original-case names for SQL (critical for PostgreSQL case-sensitivity)
        if (tables.size() == 1) {
            String t = cache.originalName(tables.get(0));
            return applyLimit("SELECT * FROM " + t, limit);
        }
        if (joins.isEmpty()) {
            return "-- No join conditions detected between the provided tables.\n" +
                    "-- Tables: " + String.join(", ", tables);
        }

        // Build adjacency using UPPERCASE keys but original-case values for SQL
        Map<String, List<DetectedJoin>> adj = new LinkedHashMap<>();
        for (DetectedJoin j : joins) {
            DetectedJoin orig = j.withOriginalCase(
                    cache.originalName(j.fromTable),
                    cache.originalColumnName(j.fromTable, j.fromColumn),
                    cache.originalName(j.toTable),
                    cache.originalColumnName(j.toTable, j.toColumn));
            adj.computeIfAbsent(j.fromTable, k -> new ArrayList<>()).add(orig);
            DetectedJoin rev = orig.withOriginalCase(orig.toTable, orig.toColumn, orig.fromTable, orig.fromColumn);
            adj.computeIfAbsent(j.toTable, k -> new ArrayList<>()).add(rev);
        }

        // Pick base table (most connections)
        String base = tables.stream()
                .max(Comparator.comparingInt(t -> adj.getOrDefault(t, List.of()).size()))
                .orElse(tables.get(0));

        String baseOrig = cache.originalName(base);
        StringBuilder sql = new StringBuilder("SELECT * FROM ").append(baseOrig).append("\n");
        Set<String> joined = new LinkedHashSet<>();
        joined.add(base);

        Queue<String> queue = new ArrayDeque<>(List.of(base));
        while (!queue.isEmpty() && joined.size() < tables.size()) {
            String current = queue.poll();
            for (DetectedJoin j : adj.getOrDefault(current, List.of())) {
                String otherUpper = j.toTable.toUpperCase();
                if (joined.contains(otherUpper))
                    continue;
                if (!tables.contains(otherUpper))
                    continue;
                String onClause = buildJoinCondition(
                        j.fromTable.toUpperCase(), j.fromColumn.toUpperCase(),
                        j.toTable.toUpperCase(), j.toColumn.toUpperCase());
                sql.append(joinKeyword).append(" ").append(j.toTable)
                        .append(" ON ").append(onClause)
                        .append("\n");
                joined.add(otherUpper);
                queue.add(otherUpper);
            }
        }

        // Unreachable tables
        for (String t : tables) {
            if (!joined.contains(t)) {
                sql.append("-- WARNING: no join path found to ").append(cache.originalName(t)).append("\n");
                sql.append("CROSS JOIN ").append(cache.originalName(t)).append("\n");
            }
        }

        return applyLimit(sql.toString().trim(), limit);
    }

    // Backward-compat overload defaulting to INNER JOIN
    private String buildSql(List<String> tables, List<DetectedJoin> joins, int limit) {
        return buildSql(tables, joins, limit, "INNER");
    }
}