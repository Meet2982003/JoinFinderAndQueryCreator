package com.mt.fk.service;

import com.mt.fk.model.JoinType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Custom Smart Join — user specifies WHICH join type to use for each table.
 *
 * POST /api/relationships/custom-join
 * {
 * "baseTable": "tm_mm_item",
 * "joins": [
 * { "table": "tm_mm_item_type", "joinType": "LEFT" },
 * { "table": "tm_mm_sub_category", "joinType": "INNER" },
 * { "table": "tm_mm_main_category", "joinType": "FULL_OUTER" }
 * ],
 * "selectColumns": ["tm_mm_item.ite_item_id", "tm_mm_item_type.itm_name"], //
 * optional
 * "whereClause": "tm_mm_item.ite_active = true", // optional
 * "orderBy": "tm_mm_item.ite_item_id DESC", // optional
 * "limit": 10,
 * "execute": true
 * }
 *
 * Join column detection works the same as SmartJoinService:
 * strip 1-3 leading segments from each column → check if result exists in
 * target table.
 * Type mismatches are handled automatically with CAST.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CustomSmartJoinService {

    private final SchemaMetadataCache cache;
    private final JdbcTemplate jdbc;
    private final javax.sql.DataSource dataSource;

    private volatile String sqlDialect = null;

    // ── Request / Response models ─────────────────────────────────────────────

    public static class JoinEntry {
        public String table;
        public String joinType; // INNER | LEFT | RIGHT | FULL_OUTER | CROSS
        // Optional manual overrides — leave null for auto-detection
        public String onLeftColumn; // column on the already-joined side
        public String onRightColumn; // column on 'table'
    }

    public static class CustomJoinRequest {
        public String baseTable;
        public List<JoinEntry> joins;
        public List<String> selectColumns; // null or empty = SELECT *
        public String whereClause;
        public String orderBy;
        public int limit = 10;
        public boolean execute = true;
    }

    public static class JoinStepInfo {
        public String table;
        public String joinType;
        public String onCondition; // the actual ON clause used
        public String detectionMethod; // AUTO_DETECTED | MANUAL_OVERRIDE | NOT_FOUND
        public String warning; // non-null if something looks off
    }

    public static class CustomJoinResult {
        public String generatedSql;
        public List<JoinStepInfo> joinSteps; // one per join — explains how each ON was built
        public List<Map<String, Object>> rows;
        public int rowCount;
        public String error;
        public long executionTimeMs;
    }

    // ── Main entry point ─────────────────────────────────────────────────────

    public CustomJoinResult execute(CustomJoinRequest req) {
        CustomJoinResult result = new CustomJoinResult();
        result.joinSteps = new ArrayList<>();
        result.rows = Collections.emptyList();

        if (req.baseTable == null || req.joins == null || req.joins.isEmpty()) {
            result.error = "baseTable and at least one join entry are required.";
            return result;
        }

        String base = req.baseTable.toUpperCase();
        if (!cache.tableExists(base)) {
            result.error = "Base table not found in cache: " + req.baseTable
                    + ". Call GET /api/cache/status to see available tables.";
            return result;
        }

        // Track all tables in the FROM/JOIN clause for column lookup (UPPERCASE)
        List<String> joinedTables = new ArrayList<>();
        joinedTables.add(base);

        // ── Build SELECT clause ───────────────────────────────────────────────
        String selectClause;
        if (req.selectColumns != null && !req.selectColumns.isEmpty()) {
            selectClause = String.join(", ", req.selectColumns);
        } else {
            selectClause = "*";
        }

        // ── Start SQL ─────────────────────────────────────────────────────────
        StringBuilder sql = new StringBuilder("SELECT ")
                .append(selectClause)
                .append("\nFROM ")
                .append(cache.originalName(base))
                .append("\n");

        // ── Process each join ─────────────────────────────────────────────────
        for (JoinEntry entry : req.joins) {
            if (entry.table == null || entry.table.isBlank())
                continue;

            String targetUpper = entry.table.toUpperCase();
            JoinStepInfo step = new JoinStepInfo();
            step.table = targetUpper;
            step.joinType = normalizeJoinType(entry.joinType);

            // Validate target table
            if (!cache.tableExists(targetUpper)) {
                step.detectionMethod = "NOT_FOUND";
                step.warning = "Table not found in cache: " + entry.table;
                step.onCondition = "/* table not found */";
                sql.append("-- WARNING: ").append(entry.table).append(" not found in cache\n");
                result.joinSteps.add(step);
                continue;
            }

            // ── Resolve ON condition ──────────────────────────────────────────
            String onCondition;

            if (entry.onLeftColumn != null && entry.onRightColumn != null) {
                // Manual override supplied by user
                String leftTable = findTableForColumn(entry.onLeftColumn, joinedTables);
                String leftOrig = cache.originalName(leftTable != null ? leftTable : base);
                String rightOrig = cache.originalName(targetUpper);
                String leftColOrig = entry.onLeftColumn;
                String rightColOrig = entry.onRightColumn;
                onCondition = buildTypeSafeOn(
                        leftTable != null ? leftTable : base, entry.onLeftColumn, leftOrig, leftColOrig,
                        targetUpper, entry.onRightColumn, rightOrig, rightColOrig);
                step.detectionMethod = "MANUAL_OVERRIDE";
            } else {
                // Auto-detect: scan columns of joinedTables vs target
                DetectedLink link = autoDetect(joinedTables, targetUpper);
                if (link != null) {
                    onCondition = buildTypeSafeOn(
                            link.leftTable, link.leftCol,
                            cache.originalName(link.leftTable),
                            cache.originalColumnName(link.leftTable, link.leftCol),
                            targetUpper, link.rightCol,
                            cache.originalName(targetUpper),
                            cache.originalColumnName(targetUpper, link.rightCol));
                    step.detectionMethod = "AUTO_DETECTED";
                } else {
                    onCondition = "/* could not auto-detect join condition */";
                    step.warning = "No join column found between "
                            + joinedTables + " and " + entry.table
                            + ". Add onLeftColumn/onRightColumn to override.";
                    step.detectionMethod = "NOT_FOUND";
                }
            }

            step.onCondition = onCondition;

            // Append JOIN clause
            String joinKeyword = resolveJoinKeyword(step.joinType);
            sql.append(joinKeyword).append(" ")
                    .append(cache.originalName(targetUpper))
                    .append(" ON ").append(onCondition).append("\n");

            joinedTables.add(targetUpper);
            result.joinSteps.add(step);
        }

        // ── WHERE clause ──────────────────────────────────────────────────────
        if (req.whereClause != null && !req.whereClause.isBlank()) {
            sql.append("WHERE ").append(req.whereClause).append("\n");
        }

        // ── ORDER BY ──────────────────────────────────────────────────────────
        if (req.orderBy != null && !req.orderBy.isBlank()) {
            sql.append("ORDER BY ").append(req.orderBy).append("\n");
        }

        result.generatedSql = applyLimit(sql.toString().stripTrailing(), req.limit);

        // ── Execute ───────────────────────────────────────────────────────────
        if (req.execute) {
            long start = System.currentTimeMillis();
            try {
                result.rows = jdbc.queryForList(result.generatedSql);
                result.rowCount = result.rows.size();
            } catch (Exception e) {
                result.error = e.getMessage();
                log.warn("Custom join SQL failed: {}", e.getMessage());
                log.warn("SQL was:\n{}", result.generatedSql);
            }
            result.executionTimeMs = System.currentTimeMillis() - start;
        }

        return result;
    }

    // ── Auto-detection ────────────────────────────────────────────────────────

    private static class DetectedLink {
        String leftTable, leftCol, rightCol;

        DetectedLink(String lt, String lc, String rc) {
            leftTable = lt;
            leftCol = lc;
            rightCol = rc;
        }
    }

    /**
     * Scan every already-joined table's columns against the target table's columns.
     * Returns the first match found using the prefix-strip strategy.
     */
    private DetectedLink autoDetect(List<String> alreadyJoined, String targetTable) {
        List<String> targetCols = cache.getColumns(targetTable).stream()
                .map(c -> c.getColumnName().toUpperCase())
                .collect(Collectors.toList());
        Set<String> targetColSet = new HashSet<>(targetCols);

        // Pass 1: strip prefix from left side → find in target
        for (String leftTable : alreadyJoined) {
            for (var col : cache.getColumns(leftTable)) {
                String colUpper = col.getColumnName().toUpperCase();
                if (!isFkCandidate(colUpper) || colUpper.length() < 8)
                    continue;
                String[] parts = colUpper.split("_");
                for (int skip = 1; skip < Math.min(parts.length, 4); skip++) {
                    String suffix = joinParts(parts, skip);
                    if (suffix.length() < 6)
                        continue;
                    if (targetColSet.contains(suffix)) {
                        log.info("Auto-detected: {}.{} → {}.{}", leftTable, colUpper, targetTable, suffix);
                        return new DetectedLink(leftTable, colUpper, suffix);
                    }
                }
            }
        }

        // Pass 2: strip prefix from target side → find in already-joined
        for (String leftTable : alreadyJoined) {
            Set<String> leftCols = cache.getColumns(leftTable).stream()
                    .map(c -> c.getColumnName().toUpperCase())
                    .collect(Collectors.toSet());
            for (String colUpper : targetCols) {
                if (!isFkCandidate(colUpper) || colUpper.length() < 8)
                    continue;
                String[] parts = colUpper.split("_");
                for (int skip = 1; skip < Math.min(parts.length, 4); skip++) {
                    String suffix = joinParts(parts, skip);
                    if (suffix.length() < 6)
                        continue;
                    if (leftCols.contains(suffix)) {
                        log.info("Auto-detected (reverse): {}.{} → {}.{}", targetTable, colUpper, leftTable, suffix);
                        return new DetectedLink(leftTable, suffix, colUpper);
                    }
                }
            }
        }
        return null;
    }

    /** Returns which already-joined table owns this column name. */
    private String findTableForColumn(String colName, List<String> joinedTables) {
        for (String t : joinedTables) {
            boolean found = cache.getColumns(t).stream()
                    .anyMatch(c -> c.getColumnName().equalsIgnoreCase(colName));
            if (found)
                return t;
        }
        return null;
    }

    // ── Type-safe ON condition ────────────────────────────────────────────────

    private String buildTypeSafeOn(String leftTableU, String leftColU, String leftTableO, String leftColO,
            String rightTableU, String rightColU, String rightTableO, String rightColO) {
        String lt = getColType(leftTableU, leftColU);
        String rt = getColType(rightTableU, rightColU);
        String leftExpr = leftTableO + "." + leftColO;
        String rightExpr = rightTableO + "." + rightColO;
        if (!lt.equals("UNKNOWN") && !rt.equals("UNKNOWN") && !typesCompatible(lt, rt)) {
            String target = isNumeric(lt) ? toPgNumeric(lt) : isNumeric(rt) ? toPgNumeric(rt) : null;
            if (target != null) {
                if (isString(lt))
                    leftExpr = "CAST(" + leftExpr + " AS " + target + ")";
                if (isString(rt))
                    rightExpr = "CAST(" + rightExpr + " AS " + target + ")";
            }
        }
        return leftExpr + " = " + rightExpr;
    }

    private String getColType(String table, String col) {
        return cache.getColumns(table).stream()
                .filter(c -> c.getColumnName().equalsIgnoreCase(col))
                .map(c -> c.getDataType() == null ? "UNKNOWN" : c.getDataType().toUpperCase())
                .findFirst().orElse("UNKNOWN");
    }

    // ── Join type resolution ──────────────────────────────────────────────────

    private String normalizeJoinType(String raw) {
        if (raw == null)
            return "INNER";
        return raw.toUpperCase().replace(" ", "_").replace("FULL_OUTER", "FULL_OUTER");
    }

    private String resolveJoinKeyword(String normalized) {
        return switch (normalized) {
            case "LEFT" -> "LEFT JOIN";
            case "RIGHT" -> "RIGHT JOIN";
            case "FULL_OUTER",
                    "FULL OUTER" ->
                "FULL OUTER JOIN";
            case "CROSS" -> "CROSS JOIN";
            default -> "INNER JOIN"; // INNER or anything unrecognized
        };
    }

    // ── LIMIT / dialect ──────────────────────────────────────────────────────

    private String detectDialect() {
        if (sqlDialect != null)
            return sqlDialect;
        try (Connection conn = dataSource.getConnection()) {
            String db = conn.getMetaData().getDatabaseProductName().toUpperCase();
            sqlDialect = db.contains("ORACLE") ? "ORACLE"
                    : db.contains("MICROSOFT") || db.contains("SQL SERVER") ? "SQLSERVER"
                            : db.contains("POSTGRESQL") ? "POSTGRES"
                                    : "MYSQL";
            log.info("SQL dialect detected: {}", sqlDialect);
        } catch (Exception e) {
            sqlDialect = "MYSQL";
        }
        return sqlDialect;
    }

    private String applyLimit(String sql, int limit) {
        String trimmed = sql.stripTrailing();
        return switch (detectDialect()) {
            case "ORACLE" -> "SELECT * FROM (\n" + trimmed + "\n) WHERE ROWNUM <= " + limit;
            case "SQLSERVER" -> trimmed.replaceFirst("(?i)SELECT ", "SELECT TOP " + limit + " ");
            default -> trimmed + "\nLIMIT " + limit;
        };
    }

    // ── Utility ──────────────────────────────────────────────────────────────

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

    private boolean isNumeric(String t) {
        return t.matches(
                "(INT|INT2|INT4|INT8|INT16|BIGINT|SMALLINT|INTEGER|SERIAL|BIGSERIAL|NUMERIC|NUMBER|DECIMAL|FLOAT|FLOAT4|FLOAT8|DOUBLE.*)");
    }

    private boolean isString(String t) {
        return t.matches("(VARCHAR|VARCHAR2|CHAR|BPCHAR|TEXT|NVARCHAR|NCHAR|CHARACTER.*)");
    }

    private boolean typesCompatible(String a, String b) {
        if (a.equals(b))
            return true;
        if (isNumeric(a) && isNumeric(b))
            return true;
        if (isString(a) && isString(b))
            return true;
        return false;
    }

    private String toPgNumeric(String t) {
        return switch (t) {
            case "INT2", "SMALLINT" -> "SMALLINT";
            case "INT4", "INTEGER", "INT" -> "INTEGER";
            default -> "BIGINT";
        };
    }
}
