package com.mt.fk.controller;

import com.mt.fk.model.*;
import com.mt.fk.service.CustomQueryBuilderService;
import com.mt.fk.service.RelationshipFinderService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * REST API for database relationship discovery and custom JOIN queries.
 *
 * ENDPOINT SUMMARY
 * GET /api/relationships/table/{name} - Single-table analysis
 * GET /api/relationships/schema - Full ER graph
 * GET /api/relationships/all-paths?from=&to= - All paths between 2 tables
 * POST /api/relationships/multi-table - N-table relationship analysis
 * GET /api/relationships/join?table1=&table2= - Execute a direct FK JOIN
 * GET /api/relationships/join-types - List all available JOIN types
 * POST /api/relationships/query - Custom JOIN query (user-defined types)
 * POST /api/relationships/query/preview - Preview SQL without executing
 */
@Slf4j
@RestController
@RequestMapping("/api/relationships")
@RequiredArgsConstructor
public class RelationshipController {

    private final RelationshipFinderService service;
    private final CustomQueryBuilderService queryBuilder;
    private final com.mt.fk.service.SmartJoinService smartJoinService;
    private final com.mt.fk.service.CustomSmartJoinService customSmartJoinService;

    // ── 1. Analyze a single table ──────────────────────────────────────────────

    /**
     * GET /api/relationships/table/{tableName}
     * Returns columns, outgoing/incoming FKs, relationship types, sample joined
     * rows.
     */
    @GetMapping("/table/{tableName}")
    public ResponseEntity<TableRelationshipResult> analyzeTable(@PathVariable String tableName) {
        log.info("Analyzing table: {}", tableName);
        return ResponseEntity.ok(service.analyzeTable(tableName));
    }

    // ── 2. Full schema graph ───────────────────────────────────────────────────

    /**
     * GET /api/relationships/schema
     * Returns every table and every FK in the schema. Good for rendering ER
     * diagrams.
     */
    @GetMapping("/schema")
    public ResponseEntity<SchemaGraph> getSchemaGraph() {
        return ResponseEntity.ok(service.buildSchemaGraph());
    }

    // ── 3. All paths between two tables ───────────────────────────────────────

    /**
     * GET /api/relationships/all-paths?from=ORDERS&to=LOCATIONS&maxDepth=5
     *
     * Returns EVERY possible join path between two tables.
     * Each path has: tables visited, FK hops, generated SQL, description.
     */
    @GetMapping("/all-paths")
    public ResponseEntity<?> findAllPaths(
            @RequestParam String from,
            @RequestParam String to,
            @RequestParam(defaultValue = "5") int maxDepth) {

        log.info("Finding all paths: {} to {}", from, to);
        List<RelationshipPath> paths = service.findAllPaths(from, to, maxDepth);
        return ResponseEntity.ok(Map.of(
                "from", from, "to", to,
                "totalPaths", paths.size(),
                "paths", paths));
    }

    // ── 4. Multi-table analysis ────────────────────────────────────────────────

    /**
     * POST /api/relationships/multi-table
     * Body: { "tables": ["ORDERS","USERS","LOCATIONS"], "limit": 10 }
     *
     * Returns direct FKs, all pair paths, optimal join order,
     * auto-generated combined SQL, and sample data.
     */
    @PostMapping("/multi-table")
    public ResponseEntity<MultiTableAnalysis> analyzeMultipleTables(
            @RequestBody MultiTableRequest request) {

        log.info("Multi-table analysis: {}", request.getTables());
        return ResponseEntity.ok(service.analyzeMultipleTables(request.getTables(), request.getLimit()));
    }

    // ── 5. Execute a simple direct JOIN ───────────────────────────────────────

    /**
     * GET /api/relationships/join?table1=ORDERS&table2=USERS&limit=10
     * Auto-detects FK and executes INNER JOIN. For custom join types use /query.
     */
    @GetMapping("/join")
    public ResponseEntity<?> fetchJoinedData(
            @RequestParam String table1,
            @RequestParam String table2,
            @RequestParam(defaultValue = "10") int limit) {

        log.info("Direct join: {} x {}", table1, table2);
        try {
            List<Map<String, Object>> rows = service.fetchJoinedData(table1, table2, limit);
            return ResponseEntity.ok(Map.of(
                    "table1", table1, "table2", table2,
                    "totalRows", rows.size(), "rows", rows));
        } catch (RuntimeException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    // ── 6. List available JOIN types ──────────────────────────────────────────

    /**
     * GET /api/relationships/join-types
     *
     * Lists all JOIN types you can pass to the /query endpoint.
     * Call this to discover valid joinType values before building a query.
     *
     * Response:
     * {
     * "availableJoinTypes": [
     * { "name": "INNER", "sql": "INNER JOIN", "description": "..." },
     * { "name": "LEFT", "sql": "LEFT JOIN", "description": "..." },
     * { "name": "RIGHT", "sql": "RIGHT JOIN", "description": "..." },
     * { "name": "FULL_OUTER", "sql": "FULL OUTER JOIN", "description": "..." },
     * { "name": "CROSS", "sql": "CROSS JOIN", "description": "..." }
     * ]
     * }
     */
    @GetMapping("/join-types")
    public ResponseEntity<?> getJoinTypes() {
        List<Map<String, String>> types = Arrays.stream(JoinType.values())
                .map(jt -> Map.of(
                        "name", jt.name(),
                        "sql", jt.toSql(),
                        "description", describeJoinType(jt)))
                .collect(Collectors.toList());

        return ResponseEntity.ok(Map.of(
                "availableJoinTypes", types,
                "defaultJoinType", JoinType.INNER.name()));
    }

    // ── 7. Custom JOIN query ───────────────────────────────────────────────────

    /**
     * POST /api/relationships/query
     *
     * Build and execute a multi-table JOIN query where YOU choose the join type
     * for each table. FK columns are auto-detected from database metadata.
     * Multi-hop paths are resolved automatically when no direct FK exists.
     *
     * Request:
     * {
     * "baseTable": "ORDERS",
     * "joins": [
     * { "table": "USERS", "joinType": "INNER" },
     * { "table": "DEPARTMENTS", "joinType": "LEFT" },
     * { "table": "LOCATIONS", "joinType": "LEFT" }
     * ],
     * "selectColumns": ["ORDERS.id", "USERS.name", "LOCATIONS.city"],
     * "whereClause": "ORDERS.status = 'DELIVERED'",
     * "orderBy": "ORDERS.placed_at DESC",
     * "limit": 20
     * }
     *
     * Response includes:
     * - generatedSql : SQL that was executed
     * - joinResolutionSteps : how each FK was detected/resolved
     * - rows : data
     * - totalRows, executionTimeMs
     *
     * Optional: pass onLeftTable + onLeftColumn + onRightColumn in a JoinSpec
     * to override FK auto-detection for that table.
     */
    @PostMapping("/query")
    public ResponseEntity<CustomQueryResult> executeCustomQuery(
            @RequestBody CustomQueryRequest request) {

        log.info("Custom query: base={}, joins={}",
                request.getBaseTable(),
                request.getJoins() != null
                        ? request.getJoins().stream()
                                .map(j -> j.getTable() + "(" + j.getJoinType() + ")")
                                .toList()
                        : "none");

        return ResponseEntity.ok(queryBuilder.executeCustomQuery(request));
    }

    // ── 8. Preview SQL without executing ──────────────────────────────────────

    /**
     * POST /api/relationships/query/preview
     *
     * Same request as /query but ONLY builds the SQL — does NOT execute it.
     * Use this to review the generated SQL before running on production data.
     *
     * Response is the same shape as /query but rows=[] and totalRows=0.
     */
    @PostMapping("/query/preview")
    public ResponseEntity<CustomQueryResult> previewCustomQuery(
            @RequestBody CustomQueryRequest request) {

        log.info("Previewing query for base={}", request.getBaseTable());
        return ResponseEntity.ok(queryBuilder.previewCustomQuery(request));
    }

    // ── 9. Smart join — detect & execute joins ONLY between provided tables ──────

    /**
     * POST /api/relationships/smart-join
     *
     * Detects join conditions ONLY between the tables you provide.
     * No global schema noise — compares columns directly between your tables.
     *
     * Request:
     * {
     * "tables": ["tl_mm_item_inventory", "tm_mm_store", "tm_mm_item"],
     * "limit": 10,
     * "execute": true
     * }
     *
     * Response:
     * {
     * "requestedTables": [...],
     * "detectedJoins": [
     * { "fromTable": "TL_MM_ITEM_INVENTORY", "fromColumn": "itin_str_store_id",
     * "toTable": "TM_MM_STORE", "toColumn": "str_store_id",
     * "confidence": "EXACT", "joinSql": "JOIN TM_MM_STORE ON ..." }
     * ],
     * "generatedSql": "SELECT * FROM TL_MM_ITEM_INVENTORY JOIN TM_MM_STORE ON ...",
     * "diagnosis": ["✅ Found 2 join(s)"],
     * "sampleData": [...]
     * }
     */
    @PostMapping("/smart-join")
    public ResponseEntity<?> smartJoin(@RequestBody SmartJoinRequest request) {
        log.info("Smart join for tables: {}", request.getTables());
        return ResponseEntity.ok(
                smartJoinService.analyzeAndJoin(
                        request.getTables(),
                        request.getLimit(),
                        request.isExecute()));
    }

    // ── 10. Custom smart join — user-specified join type per table ───────────────

    /**
     * POST /api/relationships/custom-join
     *
     * Specify WHICH join type to use for each table individually.
     * Join columns are auto-detected from column name patterns — no FK constraints
     * needed.
     *
     * Request:
     * {
     * "baseTable": "tm_mm_item",
     * "joins": [
     * { "table": "tm_mm_item_type", "joinType": "LEFT" },
     * { "table": "tm_mm_sub_category", "joinType": "INNER" },
     * { "table": "tm_mm_main_category", "joinType": "FULL_OUTER" },
     * { "table": "tm_mm_unit_of_measure","joinType": "RIGHT" }
     * ],
     * "selectColumns": ["tm_mm_item.ite_item_id", "tm_mm_item_type.itm_name"],
     * "whereClause": "tm_mm_item.ite_active = true",
     * "orderBy": "tm_mm_item.ite_item_id DESC",
     * "limit": 10,
     * "execute": true
     * }
     *
     * joinType values: INNER | LEFT | RIGHT | FULL_OUTER | CROSS
     *
     * Override auto-detection by supplying onLeftColumn + onRightColumn in a join
     * entry:
     * { "table": "tm_mm_store", "joinType": "LEFT",
     * "onLeftColumn": "itin_str_store_id", "onRightColumn": "str_store_id" }
     *
     * Response:
     * {
     * "generatedSql": "SELECT * FROM tm_mm_item\nLEFT JOIN tm_mm_item_type ON
     * ...\nINNER JOIN ...",
     * "joinSteps": [
     * { "table": "TM_MM_ITEM_TYPE", "joinType": "LEFT",
     * "onCondition": "tm_mm_item.ite_itm_item_type_id =
     * tm_mm_item_type.itm_item_type_id",
     * "detectionMethod": "AUTO_DETECTED", "warning": null }
     * ],
     * "rows": [...],
     * "rowCount": 10,
     * "executionTimeMs": 45,
     * "error": null
     * }
     */
    @PostMapping("/custom-join")
    public ResponseEntity<?> customJoin(
            @RequestBody com.mt.fk.service.CustomSmartJoinService.CustomJoinRequest request) {
        log.info("Custom join: base={}, joins={}",
                request.baseTable,
                request.joins != null
                        ? request.joins.stream().map(j -> j.table + "(" + j.joinType + ")").toList()
                        : "none");
        return ResponseEntity.ok(customSmartJoinService.execute(request));
    }

    // ── Global error handler ───────────────────────────────────────────────────

    @ExceptionHandler(RuntimeException.class)
    public ResponseEntity<Map<String, String>> handleError(RuntimeException ex) {
        log.error("API error: {}", ex.getMessage());
        return ResponseEntity.internalServerError().body(Map.of("error", ex.getMessage()));
    }

    // ── DTOs ──────────────────────────────────────────────────────────────────

    @lombok.Data
    public static class MultiTableRequest {
        private List<String> tables;
        private int limit = 10;
    }

    @lombok.Data
    public static class SmartJoinRequest {
        private List<String> tables;
        private int limit = 10;
        private boolean execute = true;
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private String describeJoinType(JoinType jt) {
        return switch (jt) {
            case INNER -> "Only rows with a match in BOTH tables";
            case LEFT -> "All rows from left table; NULLs where no right match";
            case RIGHT -> "All rows from right table; NULLs where no left match";
            case FULL_OUTER -> "All rows from both tables; NULLs where no match on either side";
            case CROSS -> "Cartesian product: every left row combined with every right row";
        };
    }
}