package com.mt.fk.service;

import com.mt.fk.model.ColumnInfo;
import com.mt.fk.model.ForeignKeyInfo;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import javax.sql.DataSource;
import java.sql.*;
import java.util.*;
import java.util.Arrays;
import java.util.stream.Collectors;

/**
 * Loads ALL schema metadata ONCE at startup in a single JDBC connection.
 *
 * FIXES IN THIS VERSION:
 *
 * 1. VIEWS SUPPORT
 * Previously only loaded "TABLE" type objects.
 * Now loads TABLE + VIEW + ALIAS + SYNONYM so that views like
 * vw_emp_ofc_mapping are included in the cache.
 *
 * 2. COLUMN-NAME BASED FK INFERENCE
 * Most real-world DBs (especially with views) have no explicit FK constraints.
 * When JDBC metadata returns zero FKs, the cache now inspects column names
 * and infers likely FK relationships using naming conventions:
 * - column named exactly "<otherTable>_id" → likely FK to that table
 * - column named exactly "<otherTable>_code" → likely FK to that table
 * - column named exactly "<prefix>_id" where prefix matches another table
 * Inferred FKs are flagged with constraintName = "INFERRED" so you can
 * distinguish them from real constraints.
 *
 * 3. CASE-INSENSITIVE TABLE MATCHING
 * All lookups normalised to UPPER_CASE so mixed-case table names work.
 *
 * 4. GRACEFUL ERROR HANDLING PER TABLE
 * A failure loading metadata for one table no longer aborts the entire cache
 * load.
 */
@Slf4j
@Component
public class SchemaMetadataCache {

    private final DataSource dataSource;

    // ── cached data ────────────────────────────────────────────────────────────
    @Getter
    private volatile List<String> allTableNames = List.of();
    /**
     * Maps UPPERCASE_NAME → exact case as stored in DB (needed for case-sensitive
     * DBs like PostgreSQL)
     */
    @Getter
    private volatile Map<String, String> originalCaseNames = Map.of();
    @Getter
    private volatile List<ForeignKeyInfo> allForeignKeys = List.of();
    @Getter
    private volatile Map<String, List<ColumnInfo>> columnsByTable = Map.of();
    @Getter
    private volatile Map<String, Set<String>> primaryKeysByTable = Map.of();
    @Getter
    private volatile Map<String, List<ForeignKeyInfo>> outgoingFksByTable = Map.of();
    @Getter
    private volatile Map<String, List<ForeignKeyInfo>> incomingFksByTable = Map.of();
    @Getter
    private volatile Map<String, Set<String>> uniqueColsByTable = Map.of();
    @Getter
    private volatile Map<String, List<ForeignKeyInfo>> adjacencyMap = Map.of();

    @Getter
    private volatile long lastLoadedAt = 0;
    @Getter
    private volatile boolean loaded = false;
    @Getter
    private volatile int inferredFkCount = 0;

    // Object types to load from JDBC — covers tables AND views
    private static final String[] OBJECT_TYPES = { "TABLE", "VIEW", "ALIAS", "SYNONYM" };

    public SchemaMetadataCache(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Startup
    // ─────────────────────────────────────────────────────────────────────────

    @PostConstruct
    public void loadOnStartup() {
        log.info("Loading schema metadata cache...");
        long start = System.currentTimeMillis();
        refreshCache();
        log.info("Cache loaded in {}ms — {} objects ({} inferred FKs)",
                System.currentTimeMillis() - start,
                allTableNames.size(), inferredFkCount);
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Full reload in ONE connection
    // ─────────────────────────────────────────────────────────────────────────

    public synchronized void refreshCache() {
        try (Connection conn = dataSource.getConnection()) {
            DatabaseMetaData meta = conn.getMetaData();
            String catalog = conn.getCatalog();
            String schema = conn.getSchema();

            // 1. Load object names — KEEP original case for JDBC calls,
            // store UPPERCASE keys for all internal maps.
            // originalCase: UPPERCASE_KEY → exactCaseFromDB
            Map<String, String> originalCase = loadObjectNamesWithCase(meta, catalog, schema);
            // All internal processing uses the UPPERCASE key
            List<String> tables = new ArrayList<>(originalCase.keySet());
            log.info("Found {} tables/views (sample: {})", tables.size(),
                    tables.stream().limit(5).collect(java.util.stream.Collectors.toList()));

            // Helper: get the DB-original case for a JDBC call
            // This is the root cause fix: JDBC metadata is case-sensitive on many DBs
            java.util.function.Function<String, String> exact = t -> originalCase.getOrDefault(t.toUpperCase(), t);

            // 2. Primary keys — pass original-case table name to JDBC
            Map<String, Set<String>> pks = new HashMap<>();
            for (String t : tables) {
                try {
                    pks.put(t, loadPrimaryKeys(meta, catalog, schema, exact.apply(t)));
                } catch (Exception e) {
                    log.warn("PKs skipped for {}: {}", t, e.getMessage());
                    pks.put(t, Set.of());
                }
            }

            // 3. Unique columns
            Map<String, Set<String>> uniq = new HashMap<>();
            for (String t : tables) {
                try {
                    uniq.put(t, loadUniqueColumns(meta, catalog, schema, exact.apply(t)));
                } catch (Exception e) {
                    log.warn("Uniq skipped for {}: {}", t, e.getMessage());
                    uniq.put(t, Set.of());
                }
            }

            // 4. Columns — pass original-case name to JDBC
            Map<String, List<ColumnInfo>> cols = new HashMap<>();
            int emptyColCount = 0;
            for (String t : tables) {
                try {
                    List<ColumnInfo> c = loadColumns(meta, catalog, schema, exact.apply(t),
                            pks.getOrDefault(t, Set.of()));
                    cols.put(t, c);
                    if (c.isEmpty())
                        emptyColCount++;
                } catch (Exception e) {
                    log.warn("Cols skipped for {}: {}", t, e.getMessage());
                    cols.put(t, new ArrayList<>());
                    emptyColCount++;
                }
            }
            if (emptyColCount > 0) {
                log.warn("{}/{} tables have 0 columns loaded — JDBC metadata may require exact case",
                        emptyColCount, tables.size());
            }

            // 5. Outgoing FKs
            Map<String, List<ForeignKeyInfo>> outgoing = new HashMap<>();
            List<ForeignKeyInfo> allFks = new ArrayList<>();
            for (String t : tables) {
                try {
                    List<ForeignKeyInfo> fks = loadOutgoingFks(meta, catalog, schema,
                            exact.apply(t), uniq, cols, outgoing);
                    outgoing.put(t, fks);
                    allFks.addAll(fks);
                } catch (Exception e) {
                    log.warn("FKs skipped for {}: {}", t, e.getMessage());
                    outgoing.put(t, new ArrayList<>());
                }
            }

            // 6. Incoming FKs
            Map<String, List<ForeignKeyInfo>> incoming = new HashMap<>();
            for (String t : tables) {
                try {
                    incoming.put(t, loadIncomingFks(meta, catalog, schema, exact.apply(t), uniq, cols, outgoing));
                } catch (Exception e) {
                    log.warn("Incoming FKs skipped for {}: {}", t, e.getMessage());
                    incoming.put(t, new ArrayList<>());
                }
            }

            // 7. Infer FKs from column naming conventions
            int inferred = inferFksFromColumnNames(tables, cols, outgoing, incoming, allFks);

            // 8. Bidirectional adjacency map
            Map<String, List<ForeignKeyInfo>> adj = new HashMap<>();
            for (ForeignKeyInfo fk : allFks) {
                adj.computeIfAbsent(fk.getFromTable().toUpperCase(), k -> new ArrayList<>()).add(fk);
                adj.computeIfAbsent(fk.getToTable().toUpperCase(), k -> new ArrayList<>()).add(fk);
            }

            // Atomic swap
            this.originalCaseNames = Collections.unmodifiableMap(originalCase);
            this.allTableNames = Collections.unmodifiableList(tables);
            this.columnsByTable = Collections.unmodifiableMap(cols);
            this.primaryKeysByTable = Collections.unmodifiableMap(pks);
            this.outgoingFksByTable = Collections.unmodifiableMap(outgoing);
            this.incomingFksByTable = Collections.unmodifiableMap(incoming);
            this.uniqueColsByTable = Collections.unmodifiableMap(uniq);
            this.adjacencyMap = Collections.unmodifiableMap(adj);
            this.allForeignKeys = Collections.unmodifiableList(allFks);
            this.lastLoadedAt = System.currentTimeMillis();
            this.inferredFkCount = inferred;
            this.loaded = true;

        } catch (SQLException e) {
            log.error("Cache load failed", e);
            throw new RuntimeException("Schema cache load failed", e);
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // FK inference from column naming conventions
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Infers FK relationships when the DB has no explicit constraints (0 real FKs).
     *
     * STRATEGY — two passes:
     *
     * Pass 1 — Column-existence matching (most reliable):
     * Strip 1, 2, or 3 leading underscore-segments from the column name.
     * If the resulting string EXISTS as a column name in another table,
     * treat it as a FK join.
     *
     * Example:
     * TL_MM_ITEM_INVENTORY.inv_str_store_id
     * strip 1 → str_store_id → exists in TM_MM_STORE ✅
     * Join: TL_MM_ITEM_INVENTORY.inv_str_store_id = TM_MM_STORE.str_store_id
     *
     * Pass 2 — Table-name suffix matching (fallback):
     * Column minus _ID/_CODE suffix → try to match against known table names
     * or their stripped versions.
     *
     * Example:
     * some_table.store_id → base = "store" → matches TM_MM_STORE ✅
     *
     * All inferred FKs get constraintName = "INFERRED".
     */
    private int inferFksFromColumnNames(List<String> tables,
            Map<String, List<ColumnInfo>> cols,
            Map<String, List<ForeignKeyInfo>> outgoing,
            Map<String, List<ForeignKeyInfo>> incoming,
            List<ForeignKeyInfo> allFks) {
        int count = 0;

        // ── Build global column-name → tables index ───────────────────────────
        // "str_store_id" → ["TM_MM_STORE"]
        Map<String, List<String>> colNameToTables = new HashMap<>();
        for (String t : tables) {
            for (ColumnInfo c : cols.getOrDefault(t, List.of())) {
                colNameToTables
                        .computeIfAbsent(c.getColumnName().toUpperCase(), k -> new ArrayList<>())
                        .add(t);
            }
        }

        // ── Build short-name map for table-name matching ──────────────────────
        Map<String, String> shortNameToTable = new HashMap<>();
        for (String t : tables) {
            shortNameToTable.put(t, t);
            String s = stripCommonPrefixes(t);
            if (!s.equals(t))
                shortNameToTable.putIfAbsent(s, t);
        }

        // ── Columns already covered by real FKs ──────────────────────────────
        Set<String> covered = new HashSet<>();
        for (ForeignKeyInfo fk : allFks) {
            covered.add(fk.getFromTable() + "." + fk.getFromColumn().toUpperCase());
        }

        for (String fromTable : tables) {
            for (ColumnInfo col : cols.getOrDefault(fromTable, List.of())) {
                String colUpper = col.getColumnName().toUpperCase();
                String fkKey = fromTable + "." + colUpper;

                if (covered.contains(fkKey))
                    continue;
                if (col.isPrimaryKey())
                    continue;

                // Skip non-FK columns — must end with _ID, _CODE, _NO, _NUM, _KEY
                boolean isFkCandidate = colUpper.endsWith("_ID") || colUpper.endsWith("_CODE") ||
                        colUpper.endsWith("_NO") || colUpper.endsWith("_NUM") ||
                        colUpper.endsWith("_KEY") || colUpper.endsWith("_REF");
                if (!isFkCandidate)
                    continue;

                // Skip too-short columns
                if (colUpper.length() < 8)
                    continue;

                // Skip columns that are likely the table's OWN PK rather than a FK.
                // Heuristic: if the column name starts with the same prefix as the table name
                // AND is also the first _ID column in the table, treat it as a PK.
                // e.g. TL_MM_ITEM_INVENTORY has "itin" prefix → skip itin_item_inventory_id
                String tablePrefix = guessTablePrefix(fromTable);
                if (tablePrefix != null && colUpper.startsWith(tablePrefix + "_")) {
                    // Check if this is the "primary" ID column (first _ID col in table)
                    String firstIdCol = guessIdColumn(fromTable, cols);
                    if (colUpper.equals(firstIdCol))
                        continue;
                }

                // ── Pass 1: strip own-table prefix → find matching column ─────
                ResolvedFk resolved = resolveByColumnExistence(
                        colUpper, fromTable, colNameToTables);

                // ── Pass 2: table-name suffix fallback ───────────────────────
                if (resolved == null) {
                    resolved = resolveByTableNameSuffix(
                            colUpper, fromTable, shortNameToTable, new HashSet<>(tables), cols);
                }

                if (resolved == null)
                    continue;

                ForeignKeyInfo inferred = ForeignKeyInfo.builder()
                        .fromTable(fromTable)
                        .fromColumn(col.getColumnName())
                        .toTable(resolved.table)
                        .toColumn(resolved.pkColumn)
                        .constraintName("INFERRED")
                        .relationshipType("ONE_TO_MANY")
                        .build();

                outgoing.get(fromTable).add(inferred);
                incoming.computeIfAbsent(resolved.table, k -> new ArrayList<>()).add(inferred);
                allFks.add(inferred);
                covered.add(fkKey);
                count++;

                log.info("Inferred FK: {}.{} → {}.{}  [{}]",
                        fromTable, col.getColumnName(),
                        resolved.table, resolved.pkColumn,
                        resolved.strategy);
            }
        }

        if (count > 0)
            log.info("Total inferred FKs: {}", count);
        else
            log.warn("No FKs inferred — check /api/cache/debug/fks for details");
        return count;
    }

    // Generic column name suffixes that should NEVER be used as FK join targets
    // because they appear in hundreds of unrelated tables.
    private static final Set<String> GENERIC_COLUMN_NAMES = new HashSet<>(Arrays.asList(
            "ID", "NO", "DATE", "NAME", "CODE", "TYPE", "STATUS", "VALUE",
            "DESCRIPTION", "REMARKS", "NOTES", "FLAG", "CREATED_BY", "UPDATED_BY",
            "CREATED_AT", "UPDATED_AT", "CREATED_DATE", "UPDATED_DATE",
            "START_DATE", "END_DATE", "QUANTITY", "AMOUNT", "PRICE",
            "UNIT_PRICE", "ITEM_QUANTITY", "PURCHASE_DATE", "INSPECTION_DATE",
            "ITEM_SPECIFICATION", "UNIT_OF_MEASURE"));

    /**
     * Pass 1: Strip 1/2/3 leading segments and check if suffix exists as a
     * column in exactly ONE other table (not ambiguous).
     *
     * Rules that prevent false matches:
     * 1. Suffix must be >= 8 characters (blocks generic names like ID, NO, DATE)
     * 2. Suffix must NOT be in the GENERIC_COLUMN_NAMES blacklist
     * 3. Suffix must end with a FK-like suffix (_ID, _CODE, _NO, _NUM, _KEY)
     * OR match in exactly one other table (unambiguous)
     * 4. Suffix must exist in EXACTLY ONE other table (prevents wrong table
     * matches)
     *
     * inv_str_store_id → strip 1 → str_store_id (10 chars, ends _ID, 1 table) ✅
     * itin_item_inventory_id → strip 1 → item_inventory_id (ambiguous or wrong) →
     * skip 2 → inventory_id → etc.
     */
    private ResolvedFk resolveByColumnExistence(String colUpper, String fromTable,
            Map<String, List<String>> colNameToTables) {
        String[] parts = colUpper.split("_");
        for (int skip = 1; skip < Math.min(parts.length, 4); skip++) {
            String suffix = joinParts(parts, skip);

            // Rule 1: minimum length
            if (suffix.length() < 8)
                continue;

            // Rule 2: blacklist generic column names
            if (GENERIC_COLUMN_NAMES.contains(suffix))
                continue;

            // Rule 3: suffix must end with a FK-like token
            boolean endsFkToken = suffix.endsWith("_ID") || suffix.endsWith("_CODE") ||
                    suffix.endsWith("_NO") || suffix.endsWith("_NUM") ||
                    suffix.endsWith("_KEY") || suffix.endsWith("_REF");
            if (!endsFkToken)
                continue;

            List<String> matchedTables = colNameToTables.getOrDefault(suffix, List.of())
                    .stream().filter(t -> !t.equals(fromTable)).collect(Collectors.toList());

            if (matchedTables.isEmpty())
                continue;

            // Rule 4a: exactly one match — unambiguous
            if (matchedTables.size() == 1) {
                return new ResolvedFk(matchedTables.get(0), suffix, "column-existence skip=" + skip);
            }

            // Rule 4b: multiple tables have this column — disambiguate using the
            // prefix segments that were stripped (e.g. STR from itin_STR_store_id).
            // Prefer a table whose name CONTAINS any of the stripped prefix parts.
            String strippedPrefix = joinParts(parts, 0, skip).toUpperCase(); // e.g. "ITIN_STR"
            for (String candidate : matchedTables) {
                String candidateUpper = candidate.toUpperCase();
                // Check if any segment of the stripped prefix appears in the table name
                for (String prefixPart : strippedPrefix.split("_")) {
                    if (prefixPart.length() >= 2 && candidateUpper.contains(prefixPart)) {
                        return new ResolvedFk(candidate, suffix,
                                "column-existence skip=" + skip + " disambig-by-prefix=" + prefixPart);
                    }
                }
            }
            // Still ambiguous — take the first match rather than skipping entirely
            // (better a plausible match than none)
            return new ResolvedFk(matchedTables.get(0), suffix, "column-existence skip=" + skip + " ambiguous-first");
        }
        return null;
    }

    /**
     * Pass 2: Column minus _ID/_CODE → match against table name or short name.
     *
     * KEY RULES:
     * - Tries longest base first (smallest skip = most specific match)
     * - Base must be >= 6 chars to avoid short fragment false matches
     * - Uses only stripCommonPrefixes equality — no contains/endsWith
     * - When matched table has no detectable PK, uses the full suffix
     * as the join column (e.g. MCT_STORE_CATEGORY_ID)
     *
     * str_mct_store_category_id:
     * skip=1: base=MCT_STORE_CATEGORY →
     * stripped(TM_MM_STORE_CATEGORY)=STORE_CATEGORY ✗
     * skip=2: base=STORE_CATEGORY → stripped(TM_MM_STORE_CATEGORY)=STORE_CATEGORY ✅
     */
    private ResolvedFk resolveByTableNameSuffix(String colUpper, String fromTable,
            Map<String, String> shortNameToTable,
            Set<String> tableSet,
            Map<String, List<ColumnInfo>> cols) {
        String[] parts = colUpper.split("_");
        for (int skip = 0; skip < parts.length - 1; skip++) {
            String suffix = joinParts(parts, skip);
            String base = stripFkSuffix(suffix);
            // Minimum base length — prevents short fragments like "PO", "NO", "CAT"
            if (base == null || base.length() < 6)
                continue;

            String matched = null;

            // 1. Exact full table name match
            if (tableSet.contains(base) && !base.equals(fromTable))
                matched = base;

            // 2. Short-name map (e.g. STORE_CATEGORY → TM_MM_STORE_CATEGORY)
            if (matched == null) {
                String full = shortNameToTable.get(base);
                if (full != null && !full.equals(fromTable))
                    matched = full;
            }

            // 3. stripCommonPrefixes equality only (no contains, no endsWith)
            if (matched == null) {
                for (String t : tableSet) {
                    if (t.equals(fromTable))
                        continue;
                    if (stripCommonPrefixes(t).equals(base)) {
                        matched = t;
                        break;
                    }
                }
            }

            if (matched == null)
                continue;

            // Find join column on target table
            // Priority: 1) actual PK 2) first _ID column 3) the suffix itself
            String pkCol = findPkColumn(matched, cols);
            if (pkCol == null)
                pkCol = guessIdColumn(matched, cols);
            if (pkCol == null) {
                // Use the full suffix (e.g. MCT_STORE_CATEGORY_ID) as the join col
                // — it may be the PK even if JDBC didn't report it as such
                pkCol = suffix;
            }
            return new ResolvedFk(matched, pkCol, "table-name-suffix skip=" + skip + " base=" + base);
        }
        return null;
    }

    /**
     * Find ANY column in the table whose name ends with _ID — good PK guess when no
     * PK defined.
     */
    private String guessIdColumn(String table, Map<String, List<ColumnInfo>> cols) {
        return cols.getOrDefault(table, List.of()).stream()
                .map(c -> c.getColumnName().toUpperCase())
                .filter(c -> c.endsWith("_ID"))
                .findFirst()
                .orElse(null);
    }

    /**
     * Guess the short prefix used for columns in a table.
     * TL_MM_ITEM_INVENTORY → "ITIN" (from the first _ID column:
     * itin_item_inventory_id)
     * TM_MM_STORE → "STR" (from str_store_id)
     * Returns null if no pattern found.
     */
    private String guessTablePrefix(String table) {
        // The prefix is the first segment of the first _ID column
        // e.g. itin_item_inventory_id → "ITIN"
        String idCol = guessIdColumn(table, columnsByTable);
        if (idCol == null)
            return null;
        String[] parts = idCol.split("_");
        return parts.length > 1 ? parts[0].toUpperCase() : null;
    }

    private String joinParts(String[] parts, int fromIndex) {
        return joinParts(parts, fromIndex, parts.length);
    }

    private String joinParts(String[] parts, int fromIndex, int toIndex) {
        StringBuilder sb = new StringBuilder();
        for (int i = fromIndex; i < toIndex; i++) {
            if (i > fromIndex)
                sb.append("_");
            sb.append(parts[i]);
        }
        return sb.toString();
    }

    private String stripFkSuffix(String s) {
        if (s.endsWith("_ID"))
            return s.substring(0, s.length() - 3);
        if (s.endsWith("_CODE"))
            return s.substring(0, s.length() - 5);
        if (s.endsWith("_NO"))
            return s.substring(0, s.length() - 3);
        if (s.endsWith("_NUM"))
            return s.substring(0, s.length() - 4);
        if (s.endsWith("_KEY"))
            return s.substring(0, s.length() - 4);
        if (s.endsWith("_REF"))
            return s.substring(0, s.length() - 4);
        return null;
    }

    /** Strip enterprise DB prefixes: TM_MM_SUB_CATEGORY → SUB_CATEGORY */
    private String stripCommonPrefixes(String tableName) {
        String t = tableName.toUpperCase();
        t = t.replaceFirst("^[A-Z]{2,3}_", "");
        t = t.replaceFirst("^[A-Z]{2,3}_", "");
        return t;
    }

    /** Find the declared PK column for a table (first PK column). */
    private String findPkColumn(String tableName, Map<String, List<ColumnInfo>> cols) {
        return cols.getOrDefault(tableName, List.of()).stream()
                .filter(ColumnInfo::isPrimaryKey)
                .map(ColumnInfo::getColumnName)
                .findFirst().orElse(null);
    }

    /** Simple DTO returned by resolver methods. */
    private static class ResolvedFk {
        final String table;
        final String pkColumn;
        final String strategy;

        ResolvedFk(String table, String pkColumn, String strategy) {
            this.table = table;
            this.pkColumn = pkColumn;
            this.strategy = strategy;
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Public lookups (all from memory)
    // ─────────────────────────────────────────────────────────────────────────

    public List<ColumnInfo> getColumns(String tableName) {
        return columnsByTable.getOrDefault(tableName.toUpperCase(), List.of());
    }

    public List<ForeignKeyInfo> getOutgoingFks(String tableName) {
        return outgoingFksByTable.getOrDefault(tableName.toUpperCase(), List.of());
    }

    public List<ForeignKeyInfo> getIncomingFks(String tableName) {
        return incomingFksByTable.getOrDefault(tableName.toUpperCase(), List.of());
    }

    public List<ForeignKeyInfo> getAdjacentFks(String tableName) {
        return adjacencyMap.getOrDefault(tableName.toUpperCase(), List.of());
    }

    public boolean isColumnUnique(String tableName, String columnName) {
        return uniqueColsByTable
                .getOrDefault(tableName.toUpperCase(), Set.of())
                .contains(columnName.toUpperCase());
    }

    public boolean tableExists(String tableName) {
        return allTableNames.stream().anyMatch(t -> t.equalsIgnoreCase(tableName));
    }

    /**
     * Returns the exact table name as stored in the DB (original case).
     * Use this when building SQL to avoid case-sensitivity errors on PostgreSQL.
     * e.g. originalName("TM_MM_ITEM") → "tm_mm_item" on PostgreSQL
     */
    public String originalName(String upperCaseName) {
        return originalCaseNames.getOrDefault(upperCaseName.toUpperCase(), upperCaseName);
    }

    /**
     * Returns the exact column name as stored in the DB for a given table.
     * Falls back to the column name as-is if not found.
     */
    public String originalColumnName(String tableName, String upperCaseColName) {
        return getColumns(tableName).stream()
                .filter(c -> c.getColumnName().equalsIgnoreCase(upperCaseColName))
                .map(ColumnInfo::getColumnName)
                .findFirst()
                .orElse(upperCaseColName);
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Private JDBC loaders (called only during refreshCache)
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Load TABLE + VIEW names — returns Map of UPPERCASE_NAME → originalCaseName.
     * Preserving original case is critical: JDBC metadata calls are case-sensitive
     * on Oracle, MySQL, and many enterprise DBs.
     */
    private Map<String, String> loadObjectNamesWithCase(DatabaseMetaData meta, String catalog,
            String schema) throws SQLException {
        // LinkedHashMap preserves insertion order
        Map<String, String> result = new java.util.LinkedHashMap<>();
        for (String type : OBJECT_TYPES) {
            try (ResultSet rs = meta.getTables(catalog, schema, "%", new String[] { type })) {
                while (rs.next()) {
                    String name = rs.getString("TABLE_NAME");
                    if (name != null)
                        result.putIfAbsent(name.toUpperCase(), name);
                }
            } catch (SQLException e) {
                log.debug("Object type {} not supported: {}", type, e.getMessage());
            }
        }
        return result;
    }

    private Set<String> loadPrimaryKeys(DatabaseMetaData meta, String catalog,
            String schema, String table) throws SQLException {
        Set<String> pks = new HashSet<>();
        try (ResultSet rs = meta.getPrimaryKeys(catalog, schema, table)) {
            while (rs.next())
                pks.add(rs.getString("COLUMN_NAME").toUpperCase());
        }
        return pks;
    }

    private Set<String> loadUniqueColumns(DatabaseMetaData meta, String catalog,
            String schema, String table) throws SQLException {
        Set<String> unique = new HashSet<>();
        try (ResultSet rs = meta.getIndexInfo(catalog, schema, table, true, false)) {
            while (rs.next()) {
                String col = rs.getString("COLUMN_NAME");
                if (col != null)
                    unique.add(col.toUpperCase());
            }
        }
        return unique;
    }

    private List<ColumnInfo> loadColumns(DatabaseMetaData meta, String catalog, String schema,
            String table, Set<String> pks) throws SQLException {
        List<ColumnInfo> cols = new ArrayList<>();
        try (ResultSet rs = meta.getColumns(catalog, schema, table, "%")) {
            while (rs.next()) {
                String colName = rs.getString("COLUMN_NAME");
                cols.add(ColumnInfo.builder()
                        .columnName(colName)
                        .dataType(rs.getString("TYPE_NAME"))
                        .columnSize(rs.getInt("COLUMN_SIZE"))
                        .nullable(rs.getInt("NULLABLE") == DatabaseMetaData.columnNullable)
                        .primaryKey(pks.contains(colName.toUpperCase()))
                        .defaultValue(rs.getString("COLUMN_DEF"))
                        .build());
            }
        }
        return cols;
    }

    private List<ForeignKeyInfo> loadOutgoingFks(DatabaseMetaData meta, String catalog, String schema,
            String table,
            Map<String, Set<String>> uniqMap,
            Map<String, List<ColumnInfo>> colsMap,
            Map<String, List<ForeignKeyInfo>> outgoingMap) throws SQLException {
        List<ForeignKeyInfo> fks = new ArrayList<>();
        try (ResultSet rs = meta.getImportedKeys(catalog, schema, table)) {
            while (rs.next()) {
                String fromTable = rs.getString("FKTABLE_NAME").toUpperCase();
                String fromCol = rs.getString("FKCOLUMN_NAME");
                String toTable = rs.getString("PKTABLE_NAME").toUpperCase();
                String toCol = rs.getString("PKCOLUMN_NAME");
                fks.add(ForeignKeyInfo.builder()
                        .fromTable(fromTable).fromColumn(fromCol)
                        .toTable(toTable).toColumn(toCol)
                        .constraintName(rs.getString("FK_NAME"))
                        .relationshipType(determineRelType(fromTable, fromCol, uniqMap, colsMap, outgoingMap))
                        .build());
            }
        }
        return fks;
    }

    private List<ForeignKeyInfo> loadIncomingFks(DatabaseMetaData meta, String catalog, String schema,
            String table,
            Map<String, Set<String>> uniqMap,
            Map<String, List<ColumnInfo>> colsMap,
            Map<String, List<ForeignKeyInfo>> outgoingMap) throws SQLException {
        List<ForeignKeyInfo> fks = new ArrayList<>();
        try (ResultSet rs = meta.getExportedKeys(catalog, schema, table)) {
            while (rs.next()) {
                String fromTable = rs.getString("FKTABLE_NAME").toUpperCase();
                String fromCol = rs.getString("FKCOLUMN_NAME");
                String toTable = rs.getString("PKTABLE_NAME").toUpperCase();
                String toCol = rs.getString("PKCOLUMN_NAME");
                fks.add(ForeignKeyInfo.builder()
                        .fromTable(fromTable).fromColumn(fromCol)
                        .toTable(toTable).toColumn(toCol)
                        .constraintName(rs.getString("FK_NAME"))
                        .relationshipType(determineRelType(fromTable, fromCol, uniqMap, colsMap, outgoingMap))
                        .build());
            }
        }
        return fks;
    }

    private String determineRelType(String fromTable, String fromCol,
            Map<String, Set<String>> uniqMap,
            Map<String, List<ColumnInfo>> colsMap,
            Map<String, List<ForeignKeyInfo>> outgoingMap) {
        if (uniqMap.getOrDefault(fromTable, Set.of()).contains(fromCol.toUpperCase()))
            return "ONE_TO_ONE";
        List<ColumnInfo> fromCols = colsMap.getOrDefault(fromTable, List.of());
        List<ForeignKeyInfo> fromFks = outgoingMap.getOrDefault(fromTable, List.of());
        if (fromCols.size() <= fromFks.size() + 1 && fromFks.size() >= 2)
            return "MANY_TO_MANY";
        return "ONE_TO_MANY";
    }
}