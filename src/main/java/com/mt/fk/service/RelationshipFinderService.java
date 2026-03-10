package com.mt.fk.service;

import com.mt.fk.model.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.stream.Collectors;

/**
 * All relationship logic — rewritten to read from SchemaMetadataCache.
 *
 * ZERO JDBC metadata calls per request.
 * Every call to buildSchemaGraph(), findAllPaths(), analyzeTable() etc.
 * now reads from pre-loaded in-memory maps, making responses near-instant.
 *
 * Only actual data queries (fetchJoinedData, sampleData) still hit the DB,
 * because those fetch real rows which must be fresh.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RelationshipFinderService {

    private final SchemaMetadataCache cache;
    private final JdbcTemplate jdbcTemplate;
    private final javax.sql.DataSource dataSource;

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
                sqlDialect = "MYSQL";
            log.info("SQL dialect: {}", sqlDialect);
        } catch (Exception e) {
            sqlDialect = "MYSQL";
        }
        return sqlDialect;
    }

    String applyLimit(String sql, int limit) {
        String trimmed = sql.stripTrailing();
        return switch (detectDialect()) {
            case "ORACLE" -> "SELECT * FROM (\n" + trimmed + "\n) WHERE ROWNUM <= " + limit;
            case "SQLSERVER" -> trimmed.replaceFirst("(?i)SELECT ", "SELECT TOP " + limit + " ");
            default -> trimmed + "\nLIMIT " + limit;
        };
    }

    // ─────────────────────────────────────────────────────────────────────────
    // 1. Single-table analysis
    // ─────────────────────────────────────────────────────────────────────────

    public TableRelationshipResult analyzeTable(String tableName) {
        String upper = tableName.toUpperCase();

        if (!cache.tableExists(upper)) {
            throw new RuntimeException("Table not found: " + tableName
                    + ". Available tables: " + cache.getAllTableNames());
        }

        List<ColumnInfo> columns = cache.getColumns(upper);
        List<ForeignKeyInfo> outgoing = cache.getOutgoingFks(upper);
        List<ForeignKeyInfo> incoming = cache.getIncomingFks(upper);

        return TableRelationshipResult.builder()
                .tableName(upper)
                .columns(columns)
                .outgoingForeignKeys(outgoing)
                .incomingForeignKeys(incoming)
                .relationshipSummary(buildSingleTableSummary(upper, outgoing, incoming))
                .sampleJoinedData(fetchSampleJoinedData(outgoing, 5))
                .build();
    }

    // ─────────────────────────────────────────────────────────────────────────
    // 2. Full schema graph
    // ─────────────────────────────────────────────────────────────────────────

    public SchemaGraph buildSchemaGraph() {
        List<ForeignKeyInfo> all = cache.getAllForeignKeys();
        return SchemaGraph.builder()
                .allTables(cache.getAllTableNames())
                .allRelationships(all)
                .totalTables(cache.getAllTableNames().size())
                .totalRelationships(all.size())
                .build();
    }

    // ─────────────────────────────────────────────────────────────────────────
    // 3. Find ALL paths between two tables (BFS over in-memory adjacency map)
    // ─────────────────────────────────────────────────────────────────────────

    public List<RelationshipPath> findAllPaths(String fromTable, String toTable, int maxDepth) {
        String from = fromTable.toUpperCase();
        String to = toTable.toUpperCase();

        List<RelationshipPath> results = new ArrayList<>();

        Queue<TableNode> queue = new LinkedList<>();
        queue.add(new TableNode(from, new ArrayList<>(List.of(from)), new ArrayList<>()));

        while (!queue.isEmpty()) {
            TableNode node = queue.poll();
            if (node.getHopsSoFar().size() >= maxDepth)
                continue;

            for (ForeignKeyInfo fk : cache.getAdjacentFks(node.getCurrentTable())) {
                String neighbor = fk.getFromTable().equalsIgnoreCase(node.getCurrentTable())
                        ? fk.getToTable().toUpperCase()
                        : fk.getFromTable().toUpperCase();

                if (node.getPathSoFar().contains(neighbor))
                    continue;

                List<String> newPath = new ArrayList<>(node.getPathSoFar());
                List<ForeignKeyInfo> newHops = new ArrayList<>(node.getHopsSoFar());
                newPath.add(neighbor);
                newHops.add(fk);

                if (neighbor.equalsIgnoreCase(to)) {
                    results.add(RelationshipPath.builder()
                            .tables(newPath)
                            .hops(newHops)
                            .hopCount(newHops.size())
                            .generatedSql(buildJoinSqlFromPath(newPath, newHops))
                            .description(buildPathDescription(newPath, newHops))
                            .build());
                } else {
                    queue.add(new TableNode(neighbor, newPath, newHops));
                }
            }
        }

        results.sort(Comparator.comparingInt(RelationshipPath::getHopCount));
        return results;
    }

    // ─────────────────────────────────────────────────────────────────────────
    // 4. Multi-table analysis
    // ─────────────────────────────────────────────────────────────────────────

    public MultiTableAnalysis analyzeMultipleTables(List<String> tables, int limit) {
        List<String> upper = tables.stream().map(String::toUpperCase).collect(Collectors.toList());
        log.info("Multi-table analysis for: {}", upper);

        // ── Validate all tables exist in cache ─────────────────────────────────
        List<String> notFound = upper.stream()
                .filter(t -> !cache.tableExists(t))
                .collect(Collectors.toList());
        if (!notFound.isEmpty()) {
            log.warn("Tables not found in cache: {}", notFound);
        }

        // ── Log FK counts per table to diagnose empty results ─────────────────
        for (String t : upper) {
            int adj = cache.getAdjacentFks(t).size();
            log.info("Table {} has {} adjacent FK edges in cache", t, adj);
            if (adj == 0) {
                log.warn("  → {} has 0 FKs — BFS cannot traverse from/to this table. " +
                        "Check /api/cache/debug/table/{} for diagnosis.", t, t);
            }
        }

        List<ForeignKeyInfo> directFKs = findDirectRelationships(upper);
        Map<String, List<RelationshipPath>> pairPaths = findAllPairPaths(upper, 6);
        List<String> joinOrder = computeOptimalJoinOrder(upper);
        String combinedSql = buildOptimalCombinedSql(joinOrder, limit);
        List<String> summary = buildMultiTableSummary(upper, directFKs, pairPaths);

        // ── Append diagnostic info to summary when empty ─────────────────────
        if (directFKs.isEmpty() && pairPaths.values().stream().allMatch(List::isEmpty)) {
            summary.add("");
            summary.add("=== DIAGNOSIS ===");
            for (String t : upper) {
                int adjCount = cache.getAdjacentFks(t).size();
                summary.add("  " + t + ": " + adjCount + " FK edge(s) in cache"
                        + (adjCount == 0 ? " ← NO FKs — this table is isolated" : ""));
                if (adjCount > 0) {
                    cache.getAdjacentFks(t).stream().limit(5)
                            .forEach(fk -> summary.add("    e.g. " + fk.getFromTable() + "." + fk.getFromColumn()
                                    + " → " + fk.getToTable() + "." + fk.getToColumn()));
                }
            }
            summary.add("");
            summary.add("  Tables not in cache: " + notFound);
            summary.add("  Hint: call POST /api/cache/refresh then retry.");
            summary.add("  Hint: call GET /api/cache/debug/table/<tableName> for each table above.");
        }

        List<Map<String, Object>> sampleData = Collections.emptyList();
        try {
            if (!combinedSql.isBlank() && !combinedSql.contains("CROSS JOIN")) {
                sampleData = jdbcTemplate.queryForList(combinedSql);
            }
        } catch (Exception e) {
            log.warn("Could not execute combined SQL: {}", e.getMessage());
        }

        return MultiTableAnalysis.builder()
                .requestedTables(upper)
                .directRelationships(directFKs)
                .allPathsBetweenPairs(pairPaths)
                .optimalJoinOrder(joinOrder)
                .optimalCombinedSql(combinedSql)
                .relationshipSummary(summary)
                .sampleData(sampleData)
                .build();
    }

    // ─────────────────────────────────────────────────────────────────────────
    // 5. Fetch joined data (still hits DB — fetches actual rows)
    // ─────────────────────────────────────────────────────────────────────────

    public List<Map<String, Object>> fetchJoinedData(String table1, String table2, int limit) {
        ForeignKeyInfo fk = findDirectFk(table1.toUpperCase(), table2.toUpperCase());
        if (fk == null) {
            throw new RuntimeException("No direct FK between " + table1 + " and " + table2
                    + ". Use /api/relationships/all-paths or /api/relationships/multi-table.");
        }
        String sql = applyLimit(String.format("SELECT * FROM %s t1 JOIN %s t2 ON t1.%s = t2.%s",
                cache.originalName(fk.getFromTable()),
                cache.originalName(fk.getToTable()),
                cache.originalColumnName(fk.getFromTable(), fk.getFromColumn()),
                cache.originalColumnName(fk.getToTable(), fk.getToColumn())), limit);
        log.debug("Join SQL: {}", sql);
        return jdbcTemplate.queryForList(sql);
    }

    // ─────────────────────────────────────────────────────────────────────────
    // INTERNAL — graph helpers (all in-memory)
    // ─────────────────────────────────────────────────────────────────────────

    private Map<String, List<RelationshipPath>> findAllPairPaths(List<String> tables, int maxDepth) {
        Map<String, List<RelationshipPath>> result = new LinkedHashMap<>();
        for (int i = 0; i < tables.size(); i++) {
            for (int j = i + 1; j < tables.size(); j++) {
                String a = tables.get(i);
                String b = tables.get(j);
                String key = a + "→" + b;
                result.put(key, findAllPaths(a, b, maxDepth));
            }
        }
        return result;
    }

    private List<ForeignKeyInfo> findDirectRelationships(List<String> tables) {
        Set<String> set = tables.stream().map(String::toUpperCase).collect(Collectors.toSet());
        return cache.getAllForeignKeys().stream()
                .filter(fk -> set.contains(fk.getFromTable().toUpperCase())
                        && set.contains(fk.getToTable().toUpperCase()))
                .collect(Collectors.toList());
    }

    private List<String> computeOptimalJoinOrder(List<String> tables) {
        if (tables.size() <= 1)
            return tables;

        // Count FK degree per table (within the whole schema)
        Map<String, Long> degree = new HashMap<>();
        for (String t : tables) {
            degree.put(t, (long) cache.getAdjacentFks(t).size());
        }

        List<String> ordered = new ArrayList<>();
        Set<String> remaining = new LinkedHashSet<>(tables);

        String start = tables.stream()
                .max(Comparator.comparingLong(t -> degree.getOrDefault(t, 0L)))
                .orElse(tables.get(0));

        ordered.add(start);
        remaining.remove(start);

        while (!remaining.isEmpty()) {
            Optional<String> next = remaining.stream()
                    .filter(c -> ordered.stream().anyMatch(e -> findDirectFk(e, c) != null))
                    .findFirst();

            if (next.isPresent()) {
                ordered.add(next.get());
                remaining.remove(next.get());
            } else {
                ordered.addAll(remaining);
                break;
            }
        }
        return ordered;
    }

    private String buildOptimalCombinedSql(List<String> orderedTables, int limit) {
        if (orderedTables.isEmpty())
            return "";
        if (orderedTables.size() == 1)
            return applyLimit("SELECT * FROM " + orderedTables.get(0), limit);

        StringBuilder sql = new StringBuilder("SELECT * FROM ")
                .append(cache.originalName(orderedTables.get(0))).append("\n");
        Set<String> alreadyJoined = new LinkedHashSet<>();
        alreadyJoined.add(orderedTables.get(0).toUpperCase());

        for (int i = 1; i < orderedTables.size(); i++) {
            String target = orderedTables.get(i).toUpperCase();

            ForeignKeyInfo link = null;
            String linkFrom = null;
            for (String joined : alreadyJoined) {
                ForeignKeyInfo candidate = findDirectFk(joined, target);
                if (candidate != null) {
                    link = candidate;
                    linkFrom = joined;
                    break;
                }
            }

            if (link != null) {
                appendJoinClause(sql, linkFrom, target, link);
            } else {
                List<RelationshipPath> paths = findAllPaths(
                        alreadyJoined.iterator().next(), target, 5);
                if (!paths.isEmpty()) {
                    RelationshipPath best = paths.get(0);
                    for (int h = 0; h < best.getHops().size(); h++) {
                        String hopTable = best.getTables().get(h + 1).toUpperCase();
                        if (!alreadyJoined.contains(hopTable)) {
                            appendJoinClause(sql,
                                    best.getTables().get(h).toUpperCase(),
                                    hopTable, best.getHops().get(h));
                            alreadyJoined.add(hopTable);
                        }
                    }
                } else {
                    sql.append("-- WARNING: no path found to ").append(cache.originalName(target)).append("\n");
                    sql.append("CROSS JOIN ").append(cache.originalName(target)).append("\n");
                }
            }
            alreadyJoined.add(target);
        }

        return applyLimit(sql.toString().trim(), limit);
    }

    // ─────────────────────────────────────────────────────────────────────────
    // INTERNAL — FK lookups from cache (no DB)
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Find a direct FK between two tables (either direction). Returns null if none.
     */
    public ForeignKeyInfo findDirectFk(String tableA, String tableB) {
        // Check A → B
        for (ForeignKeyInfo fk : cache.getOutgoingFks(tableA)) {
            if (fk.getToTable().equalsIgnoreCase(tableB))
                return fk;
        }
        // Check B → A and flip so "from" is always tableA
        for (ForeignKeyInfo fk : cache.getOutgoingFks(tableB)) {
            if (fk.getToTable().equalsIgnoreCase(tableA)) {
                return ForeignKeyInfo.builder()
                        .fromTable(fk.getToTable()).fromColumn(fk.getToColumn())
                        .toTable(fk.getFromTable()).toColumn(fk.getFromColumn())
                        .relationshipType(fk.getRelationshipType()).build();
            }
        }
        return null;
    }

    /** Find any FK between A and B in the allForeignKeys list. */
    public ForeignKeyInfo findFkInGraph(String a, String b) {
        return cache.getAllForeignKeys().stream()
                .filter(fk -> (fk.getFromTable().equalsIgnoreCase(a) && fk.getToTable().equalsIgnoreCase(b))
                        || (fk.getFromTable().equalsIgnoreCase(b) && fk.getToTable().equalsIgnoreCase(a)))
                .findFirst().orElse(null);
    }

    // ─────────────────────────────────────────────────────────────────────────
    // INTERNAL — SQL builders
    // ─────────────────────────────────────────────────────────────────────────

    public void appendJoinClause(StringBuilder sql, String leftTable,
            String rightTable, ForeignKeyInfo fk) {
        boolean leftIsFrom = fk.getFromTable().equalsIgnoreCase(leftTable);
        String leftCol = leftIsFrom ? fk.getFromColumn() : fk.getToColumn();
        String rightCol = leftIsFrom ? fk.getToColumn() : fk.getFromColumn();
        // Use original DB case for SQL — critical for PostgreSQL
        String lt = cache.originalName(leftTable);
        String rt = cache.originalName(rightTable);
        String lc = cache.originalColumnName(leftTable, leftCol);
        String rc = cache.originalColumnName(rightTable, rightCol);
        // Build type-safe ON clause with CAST if column types differ
        String onClause = buildTypeSafeCondition(leftTable, leftCol, lt, lc,
                rightTable, rightCol, rt, rc);
        sql.append("JOIN ").append(rt)
                .append(" ON ").append(onClause)
                .append("\n");
    }

    /** Wraps mismatched types in CAST — handles VARCHAR vs BIGINT join issues. */
    private String buildTypeSafeCondition(String leftTableUpper, String leftColUpper,
            String leftTableOrig, String leftColOrig,
            String rightTableUpper, String rightColUpper,
            String rightTableOrig, String rightColOrig) {
        String lt = getColType(leftTableUpper, leftColUpper);
        String rt = getColType(rightTableUpper, rightColUpper);
        String leftExpr = leftTableOrig + "." + leftColOrig;
        String rightExpr = rightTableOrig + "." + rightColOrig;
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
            case "INT8", "BIGINT", "SERIAL",
                    "BIGSERIAL", "INT16" ->
                "BIGINT";
            default -> "BIGINT";
        };
    }

    private String buildJoinSqlFromPath(List<String> tables, List<ForeignKeyInfo> hops) {
        StringBuilder sb = new StringBuilder("SELECT * FROM ")
                .append(cache.originalName(tables.get(0).toUpperCase())).append("\n");
        for (int i = 0; i < hops.size(); i++) {
            appendJoinClause(sb, tables.get(i).toUpperCase(), tables.get(i + 1).toUpperCase(), hops.get(i));
        }
        return sb.toString().trim();
    }

    private String buildPathDescription(List<String> tables, List<ForeignKeyInfo> hops) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < hops.size(); i++) {
            ForeignKeyInfo fk = hops.get(i);
            String current = tables.get(i).toUpperCase();
            boolean isFrom = fk.getFromTable().equalsIgnoreCase(current);
            if (i > 0)
                sb.append(" → ");
            sb.append(current).append(".").append(isFrom ? fk.getFromColumn() : fk.getToColumn())
                    .append(" = ").append(tables.get(i + 1).toUpperCase()).append(".")
                    .append(isFrom ? fk.getToColumn() : fk.getFromColumn());
        }
        return sb.toString();
    }

    private Map<String, List<Map<String, Object>>> fetchSampleJoinedData(
            List<ForeignKeyInfo> fks, int limit) {
        Map<String, List<Map<String, Object>>> result = new LinkedHashMap<>();
        for (ForeignKeyInfo fk : fks) {
            try {
                String sql = applyLimit(String.format("SELECT * FROM %s t1 JOIN %s t2 ON t1.%s = t2.%s",
                        cache.originalName(fk.getFromTable()),
                        cache.originalName(fk.getToTable()),
                        cache.originalColumnName(fk.getFromTable(), fk.getFromColumn()),
                        cache.originalColumnName(fk.getToTable(), fk.getToColumn())), limit);
                result.put(fk.getToTable(), jdbcTemplate.queryForList(sql));
            } catch (Exception e) {
                log.warn("Sample data failed for {}: {}", fk.getToTable(), e.getMessage());
                result.put(fk.getToTable(), Collections.emptyList());
            }
        }
        return result;
    }

    private List<String> buildSingleTableSummary(String table,
            List<ForeignKeyInfo> out,
            List<ForeignKeyInfo> in) {
        List<String> s = new ArrayList<>();
        out.forEach(fk -> s.add(String.format("[%s] %s.%s → %s.%s (outgoing)",
                fk.getRelationshipType(), fk.getFromTable(), fk.getFromColumn(),
                fk.getToTable(), fk.getToColumn())));
        in.forEach(fk -> s.add(String.format("[%s] %s.%s → %s.%s (incoming)",
                fk.getRelationshipType(), fk.getFromTable(), fk.getFromColumn(),
                fk.getToTable(), fk.getToColumn())));
        if (s.isEmpty())
            s.add("No FK relationships found for: " + table);
        return s;
    }

    private List<String> buildMultiTableSummary(List<String> tables,
            List<ForeignKeyInfo> direct,
            Map<String, List<RelationshipPath>> pairPaths) {
        List<String> s = new ArrayList<>();
        s.add("=== Multi-Table Relationship Analysis ===");
        s.add("Tables: " + String.join(", ", tables));
        s.add("");
        s.add("--- Direct FK relationships ---");
        if (direct.isEmpty()) {
            s.add("  None found directly between the given tables.");
        } else {
            direct.forEach(fk -> s.add(String.format("  [%s] %s.%s → %s.%s",
                    fk.getRelationshipType(), fk.getFromTable(), fk.getFromColumn(),
                    fk.getToTable(), fk.getToColumn())));
        }
        s.add("");
        s.add("--- All paths between each pair ---");
        pairPaths.forEach((pair, paths) -> {
            s.add("  " + pair + ": " + paths.size() + " path(s)");
            paths.forEach(p -> s.add("    [" + p.getHopCount() + " hop(s)] " + p.getDescription()));
        });
        return s;
    }
}