package com.mt.fk.controller;

import com.mt.fk.model.ColumnInfo;
import com.mt.fk.model.ForeignKeyInfo;
import com.mt.fk.service.SchemaMetadataCache;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Cache management + diagnostics endpoints.
 *
 * GET /api/cache/status — what is cached and when
 * POST /api/cache/refresh — force reload from DB
 * GET /api/cache/debug/table/{name} — see exactly what the cache holds for one
 * table
 * GET /api/cache/debug/fks — dump every FK (real + inferred) in the cache
 * GET /api/cache/debug/columns/{name}— list every column of a table as seen by
 * cache
 */
@RestController
@RequestMapping("/api/cache")
@RequiredArgsConstructor
public class CacheController {

    private final SchemaMetadataCache cache;

    // ── Status ────────────────────────────────────────────────────────────────

    @GetMapping("/status")
    public ResponseEntity<?> status() {
        return ResponseEntity.ok(Map.of(
                "loaded", cache.isLoaded(),
                "lastLoadedAt", cache.getLastLoadedAt() > 0
                        ? Instant.ofEpochMilli(cache.getLastLoadedAt()).toString()
                        : "never",
                "totalObjects", cache.getAllTableNames().size(),
                "totalForeignKeys", cache.getAllForeignKeys().size(),
                "inferredFkCount", cache.getInferredFkCount(),
                "tables", cache.getAllTableNames()));
    }

    // ── Refresh ───────────────────────────────────────────────────────────────

    @PostMapping("/refresh")
    public ResponseEntity<?> refresh() {
        long start = System.currentTimeMillis();
        cache.refreshCache();
        return ResponseEntity.ok(Map.of(
                "message", "Cache refreshed",
                "totalObjects", cache.getAllTableNames().size(),
                "foreignKeys", cache.getAllForeignKeys().size(),
                "inferredFks", cache.getInferredFkCount(),
                "durationMs", System.currentTimeMillis() - start));
    }

    // ── Debug: single table ───────────────────────────────────────────────────

    /**
     * GET /api/cache/debug/table/vw_emp_ofc_mapping
     *
     * Shows exactly what the cache holds for this table:
     * - found: is it in the cache at all?
     * - columns: every column name + type
     * - outgoingFks: FKs where THIS table is the "from" side
     * - incomingFks: FKs where OTHER tables point TO this table
     * - adjacentFks: union of both (used by BFS path-finding)
     *
     * Use this to diagnose why a table has no relationships.
     */
    @GetMapping("/debug/table/{tableName}")
    public ResponseEntity<?> debugTable(@PathVariable String tableName) {
        boolean found = cache.tableExists(tableName);

        List<ColumnInfo> cols = cache.getColumns(tableName);
        List<ForeignKeyInfo> outgoing = cache.getOutgoingFks(tableName);
        List<ForeignKeyInfo> incoming = cache.getIncomingFks(tableName);
        List<ForeignKeyInfo> adjacent = cache.getAdjacentFks(tableName);

        // Summarise FKs as readable strings
        List<String> outSummary = outgoing.stream()
                .map(fk -> String.format("[%s] %s.%s → %s.%s  (constraint: %s)",
                        fk.getRelationshipType(),
                        fk.getFromTable(), fk.getFromColumn(),
                        fk.getToTable(), fk.getToColumn(),
                        fk.getConstraintName()))
                .collect(Collectors.toList());

        List<String> inSummary = incoming.stream()
                .map(fk -> String.format("[%s] %s.%s → %s.%s  (constraint: %s)",
                        fk.getRelationshipType(),
                        fk.getFromTable(), fk.getFromColumn(),
                        fk.getToTable(), fk.getToColumn(),
                        fk.getConstraintName()))
                .collect(Collectors.toList());

        List<String> colSummary = cols.stream()
                .map(c -> String.format("%s  %s%s",
                        c.getColumnName(), c.getDataType(),
                        c.isPrimaryKey() ? "  [PK]" : ""))
                .collect(Collectors.toList());

        // Diagnosis hints
        List<String> hints = new ArrayList<>();
        if (!found) {
            hints.add("❌ Table not found in cache. Check spelling, or call POST /api/cache/refresh.");
            hints.add("   Known tables: " + cache.getAllTableNames());
        } else if (cols.isEmpty()) {
            hints.add("⚠️  Table found but has NO columns. JDBC metadata may not support this object type.");
        } else if (adjacent.isEmpty()) {
            hints.add("⚠️  Table has columns but NO FK relationships (real or inferred).");
            hints.add("   Possible causes:");
            hints.add("   1. No FK constraints defined in the DB (common with views)");
            hints.add("   2. Column names don't match naming conventions (_id / _code suffix)");
            hints.add("   3. Referenced table names don't match column name prefix");
            hints.add("   Columns that look like FKs:");
            cols.stream()
                    .filter(c -> !c.isPrimaryKey())
                    .filter(c -> {
                        String u = c.getColumnName().toUpperCase();
                        return u.endsWith("_ID") || u.endsWith("_CODE") || u.endsWith("_NO") || u.endsWith("_NUM");
                    })
                    .forEach(c -> hints.add("     → " + c.getColumnName() + " (" + c.getDataType() + ")"));
        } else {
            hints.add("✅ Table is connected with " + adjacent.size() + " FK edge(s).");
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("tableName", tableName.toUpperCase());
        result.put("found", found);
        result.put("columnCount", cols.size());
        result.put("columns", colSummary);
        result.put("outgoingFks", outSummary);
        result.put("incomingFks", inSummary);
        result.put("totalAdjacentEdges", adjacent.size());
        result.put("diagnosis", hints);
        return ResponseEntity.ok(result);
    }

    // ── Debug: all FKs ────────────────────────────────────────────────────────

    /**
     * GET /api/cache/debug/fks
     * GET /api/cache/debug/fks?table=vw_emp_ofc_mapping (filter to one table)
     * GET /api/cache/debug/fks?inferred=true (only inferred FKs)
     *
     * Dumps every FK relationship the cache knows about.
     * "INFERRED" in the constraint column = inferred from column name, not a real
     * DB constraint.
     */
    @GetMapping("/debug/fks")
    public ResponseEntity<?> debugFks(
            @RequestParam(required = false) String table,
            @RequestParam(required = false, defaultValue = "false") boolean inferred) {

        List<ForeignKeyInfo> fks = cache.getAllForeignKeys();

        if (table != null && !table.isBlank()) {
            String upper = table.toUpperCase();
            fks = fks.stream()
                    .filter(fk -> fk.getFromTable().equalsIgnoreCase(upper)
                            || fk.getToTable().equalsIgnoreCase(upper))
                    .collect(Collectors.toList());
        }

        if (inferred) {
            fks = fks.stream()
                    .filter(fk -> "INFERRED".equals(fk.getConstraintName()))
                    .collect(Collectors.toList());
        }

        List<Map<String, String>> rows = fks.stream().map(fk -> {
            Map<String, String> row = new LinkedHashMap<>();
            row.put("from", fk.getFromTable() + "." + fk.getFromColumn());
            row.put("to", fk.getToTable() + "." + fk.getToColumn());
            row.put("type", fk.getRelationshipType());
            row.put("constraint", fk.getConstraintName() != null ? fk.getConstraintName() : "");
            return row;
        }).collect(Collectors.toList());

        return ResponseEntity.ok(Map.of(
                "total", rows.size(),
                "filterTable", table != null ? table : "none",
                "onlyInferred", inferred,
                "foreignKeys", rows));
    }

    // ── Debug: columns of a table ─────────────────────────────────────────────

    /**
     * GET /api/cache/debug/columns/vw_emp_ofc_mapping
     *
     * Lists every column with its type, nullable, PK flag.
     * Highlights columns that look like FK candidates.
     */
    @GetMapping("/debug/columns/{tableName}")
    public ResponseEntity<?> debugColumns(@PathVariable String tableName) {
        List<ColumnInfo> cols = cache.getColumns(tableName);

        List<Map<String, Object>> rows = cols.stream().map(c -> {
            Map<String, Object> row = new LinkedHashMap<>();
            String u = c.getColumnName().toUpperCase();
            boolean looksLikeFk = !c.isPrimaryKey()
                    && (u.endsWith("_ID") || u.endsWith("_CODE") || u.endsWith("_NO") || u.endsWith("_NUM"));
            row.put("column", c.getColumnName());
            row.put("type", c.getDataType());
            row.put("nullable", c.isNullable());
            row.put("primaryKey", c.isPrimaryKey());
            row.put("fkCandidate", looksLikeFk);
            return row;
        }).collect(Collectors.toList());

        return ResponseEntity.ok(Map.of(
                "table", tableName.toUpperCase(),
                "found", cache.tableExists(tableName),
                "columns", rows));
    }
    // ── Diagnose: why did inference miss a specific column ────────────────────

    /**
     * GET /api/cache/debug/diagnose?table=tl_mm_item_inventory&col=inv_str_store_id
     *
     * Shows every prefix-strip attempt for a specific column and why it
     * matched or didn't match. Use this when a relationship is missing.
     */
    @GetMapping("/debug/diagnose")
    public ResponseEntity<?> diagnose(
            @RequestParam String table,
            @RequestParam String col) {

        String tableUpper = table.toUpperCase();
        String colUpper = col.toUpperCase();

        List<Map<String, Object>> attempts = new ArrayList<>();

        // Sanity check: how many tables have 0 columns?
        long tablesWithCols = cache.getAllTableNames().stream()
                .filter(t -> !cache.getColumns(t).isEmpty()).count();
        long tablesWithoutCols = cache.getAllTableNames().size() - tablesWithCols;

        // Build column-name index from cache
        Map<String, List<String>> colNameToTables = new java.util.HashMap<>();
        for (String t : cache.getAllTableNames()) {
            for (com.mt.fk.model.ColumnInfo c : cache.getColumns(t)) {
                colNameToTables
                        .computeIfAbsent(c.getColumnName().toUpperCase(), k -> new ArrayList<>())
                        .add(t);
            }
        }
        int totalIndexedColumns = colNameToTables.size();

        // Simulate prefix-strip attempts
        String[] parts = colUpper.split("_");
        for (int skip = 1; skip < parts.length; skip++) {
            StringBuilder sb = new StringBuilder();
            for (int i = skip; i < parts.length; i++) {
                if (i > skip)
                    sb.append("_");
                sb.append(parts[i]);
            }
            String suffix = sb.toString();
            List<String> matches = colNameToTables.getOrDefault(suffix, List.of())
                    .stream().filter(t -> !t.equalsIgnoreCase(tableUpper)).collect(Collectors.toList());

            Map<String, Object> attempt = new java.util.LinkedHashMap<>();
            attempt.put("skip", skip);
            attempt.put("suffix", suffix);
            attempt.put("foundInTables", matches);
            attempt.put("wouldMatch", !matches.isEmpty());
            attempts.add(attempt);
        }

        // Also show what FKs exist for this table in cache
        List<String> existingFks = cache.getAdjacentFks(table).stream()
                .map(fk -> fk.getFromTable() + "." + fk.getFromColumn() + " → "
                        + fk.getToTable() + "." + fk.getToColumn()
                        + " [" + fk.getConstraintName() + "]")
                .collect(Collectors.toList());

        String hint;
        boolean anyMatch = attempts.stream().anyMatch(a -> (boolean) a.get("wouldMatch"));
        if (tablesWithoutCols > tablesWithCols) {
            hint = "🔴 CRITICAL: " + tablesWithoutCols + "/" + cache.getAllTableNames().size()
                    + " tables have 0 columns. JDBC metadata case-sensitivity issue. "
                    + "Check application logs for 'tables have 0 columns loaded' warning.";
        } else if (!cache.tableExists(table)) {
            hint = "❌ Table not found in cache. Known tables: "
                    + cache.getAllTableNames().stream().limit(10).collect(Collectors.toList());
        } else if (cache.getColumns(table).isEmpty()) {
            hint = "❌ Table found but 0 columns loaded. JDBC getColumns() returned nothing for '"
                    + tableUpper + "'. This is a case-sensitivity issue in JDBC metadata calls.";
        } else if (anyMatch) {
            hint = "✅ Column WOULD match — call POST /api/cache/refresh to reload";
        } else {
            hint = "❌ No match found. totalIndexedColumns=" + totalIndexedColumns
                    + ". The suffix after stripping doesn't exist as a column in any other table.";
        }

        java.util.Map<String, Object> response = new java.util.LinkedHashMap<>();
        response.put("table", tableUpper);
        response.put("column", colUpper);
        response.put("tableFound", cache.tableExists(table));
        response.put("tableColumnCount", cache.getColumns(table).size());
        response.put("totalTablesInCache", cache.getAllTableNames().size());
        response.put("tablesWithColumns", tablesWithCols);
        response.put("tablesWithNoColumns", tablesWithoutCols);
        response.put("totalIndexedColumns", totalIndexedColumns);
        response.put("stripAttempts", attempts);
        response.put("existingFksOnTable", existingFks);
        response.put("hint", hint);
        return ResponseEntity.ok(response);
    }
}