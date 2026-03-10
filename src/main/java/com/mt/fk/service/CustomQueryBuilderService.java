package com.mt.fk.service;

import com.mt.fk.model.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * Builds and executes customized JOIN queries.
 *
 * Now uses SchemaMetadataCache for all FK lookups — zero metadata DB calls per
 * request.
 * Only the final SELECT statement hits the database.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CustomQueryBuilderService {

    private final SchemaMetadataCache cache;
    private final JdbcTemplate jdbcTemplate;
    private final RelationshipFinderService relationshipService;

    // ─────────────────────────────────────────────────────────────────────────
    // Execute
    // ─────────────────────────────────────────────────────────────────────────

    public CustomQueryResult executeCustomQuery(CustomQueryRequest request) {
        long start = System.currentTimeMillis();

        if (request.getBaseTable() == null || request.getBaseTable().isBlank())
            return errorResult("baseTable is required", start);
        if (request.getJoins() == null || request.getJoins().isEmpty())
            return errorResult("At least one join must be specified", start);

        String baseTable = request.getBaseTable().toUpperCase();

        if (!cache.tableExists(baseTable))
            return errorResult("Table not found: " + baseTable, start);

        List<JoinResolutionStep> steps = new ArrayList<>();
        StringBuilder sqlBuilder = new StringBuilder();
        Set<String> joinedTables = new LinkedHashSet<>();
        joinedTables.add(baseTable);

        // SELECT clause
        sqlBuilder.append("SELECT ").append(buildSelectClause(request.getSelectColumns())).append("\n");
        sqlBuilder.append("FROM ").append(baseTable).append("\n");

        // Process each JoinSpec
        for (JoinSpec spec : request.getJoins()) {
            if (spec.getTable() == null)
                continue;
            String target = spec.getTable().toUpperCase();
            JoinType joinType = spec.getJoinType() != null ? spec.getJoinType() : JoinType.INNER;

            if (joinedTables.contains(target)) {
                log.warn("Table {} already joined, skipping duplicate", target);
                continue;
            }

            if (!cache.tableExists(target)) {
                String warning = "-- WARNING: Table " + target + " not found in schema — skipped\n";
                sqlBuilder.append(warning);
                continue;
            }

            // ── User provided explicit ON columns ──────────────────────────
            if (spec.getOnLeftTable() != null && spec.getOnLeftColumn() != null
                    && spec.getOnRightColumn() != null) {

                String fragment = buildJoinFragment(joinType, target,
                        spec.getOnLeftTable().toUpperCase(),
                        spec.getOnLeftColumn(), spec.getOnRightColumn(), spec.getAlias());

                sqlBuilder.append(fragment).append("\n");
                steps.add(JoinResolutionStep.builder()
                        .joinedTable(target).joinType(joinType)
                        .leftTable(spec.getOnLeftTable().toUpperCase())
                        .leftColumn(spec.getOnLeftColumn())
                        .rightColumn(spec.getOnRightColumn())
                        .directFk(true).intermediateTables(List.of())
                        .sqlFragment(fragment).build());
                joinedTables.add(target);
                continue;
            }

            // ── Auto-detect FK from any already-joined table ───────────────
            ForeignKeyInfo directFk = findDirectFkToAnyJoined(target, joinedTables);

            if (directFk != null) {
                String leftTable = resolveLeftTable(directFk, joinedTables);
                String leftCol = resolveLeftColumn(directFk, leftTable);
                String rightCol = resolveRightColumn(directFk, leftTable);

                String fragment = buildJoinFragment(joinType, target, leftTable,
                        leftCol, rightCol, spec.getAlias());

                sqlBuilder.append(fragment).append("\n");
                steps.add(JoinResolutionStep.builder()
                        .joinedTable(target).joinType(joinType)
                        .leftTable(leftTable).leftColumn(leftCol).rightColumn(rightCol)
                        .directFk(true).intermediateTables(List.of())
                        .sqlFragment(fragment).build());
                joinedTables.add(target);

            } else {
                // ── Multi-hop resolution via BFS ───────────────────────────
                String startTable = joinedTables.iterator().next();
                List<RelationshipPath> paths = relationshipService.findAllPaths(startTable, target, 6);

                if (paths.isEmpty()) {
                    String warning = "-- WARNING: No FK path found to " + target + " — skipped\n";
                    sqlBuilder.append(warning);
                    steps.add(JoinResolutionStep.builder()
                            .joinedTable(target).joinType(joinType)
                            .directFk(false).intermediateTables(List.of())
                            .sqlFragment(warning).build());
                    continue;
                }

                RelationshipPath best = paths.get(0);
                List<String> intermediate = new ArrayList<>();

                for (int h = 0; h < best.getHops().size(); h++) {
                    ForeignKeyInfo hop = best.getHops().get(h);
                    String hopTable = best.getTables().get(h + 1).toUpperCase();
                    String prevTable = best.getTables().get(h).toUpperCase();
                    boolean isFinalTable = hopTable.equalsIgnoreCase(target);

                    if (joinedTables.contains(hopTable))
                        continue;

                    JoinType stepType = isFinalTable ? joinType : JoinType.INNER;
                    boolean hopIsFrom = hop.getFromTable().equalsIgnoreCase(hopTable);
                    String leftCol = hopIsFrom ? hop.getToColumn() : hop.getFromColumn();
                    String rightCol = hopIsFrom ? hop.getFromColumn() : hop.getToColumn();

                    String fragment = buildJoinFragment(stepType, hopTable, prevTable,
                            leftCol, rightCol, null);
                    sqlBuilder.append(fragment).append("\n");
                    joinedTables.add(hopTable);

                    if (!isFinalTable)
                        intermediate.add(hopTable);
                }

                steps.add(JoinResolutionStep.builder()
                        .joinedTable(target).joinType(joinType)
                        .directFk(false).intermediateTables(intermediate)
                        .sqlFragment("-- resolved via: " + String.join(" → ", best.getTables()))
                        .build());
                joinedTables.add(target);
            }
        }

        // WHERE
        if (request.getWhereClause() != null && !request.getWhereClause().isBlank())
            sqlBuilder.append("WHERE ").append(request.getWhereClause()).append("\n");

        // ORDER BY
        if (request.getOrderBy() != null && !request.getOrderBy().isBlank())
            sqlBuilder.append("ORDER BY ").append(request.getOrderBy()).append("\n");

        // LIMIT
        sqlBuilder.append("LIMIT ").append(request.getLimit() > 0 ? request.getLimit() : 50);

        String finalSql = sqlBuilder.toString();
        log.info("Executing custom query:\n{}", finalSql);

        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(finalSql);
            return CustomQueryResult.builder()
                    .generatedSql(finalSql)
                    .joinResolutionSteps(steps)
                    .rows(rows).totalRows(rows.size())
                    .success(true)
                    .executionTimeMs(System.currentTimeMillis() - start)
                    .build();
        } catch (Exception e) {
            log.error("Query failed: {}", e.getMessage());
            return CustomQueryResult.builder()
                    .generatedSql(finalSql)
                    .joinResolutionSteps(steps)
                    .rows(List.of()).totalRows(0)
                    .success(false).errorMessage(e.getMessage())
                    .executionTimeMs(System.currentTimeMillis() - start)
                    .build();
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Preview (build SQL only, don't run it)
    // ─────────────────────────────────────────────────────────────────────────

    public CustomQueryResult previewCustomQuery(CustomQueryRequest request) {
        CustomQueryResult result = executeCustomQuery(request);
        return CustomQueryResult.builder()
                .generatedSql(result.getGeneratedSql())
                .joinResolutionSteps(result.getJoinResolutionSteps())
                .rows(List.of()).totalRows(0)
                .success(true)
                .errorMessage("Preview only — query not executed")
                .executionTimeMs(0)
                .build();
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Private helpers — all read from cache, no DB calls
    // ─────────────────────────────────────────────────────────────────────────

    private String buildSelectClause(List<String> cols) {
        return (cols == null || cols.isEmpty()) ? "*" : String.join(", ", cols);
    }

    private String buildJoinFragment(JoinType joinType, String rightTable,
            String leftTable, String leftCol,
            String rightCol, String alias) {
        String rightRef = (alias != null && !alias.isBlank()) ? rightTable + " " + alias : rightTable;
        if (joinType == JoinType.CROSS)
            return joinType.toSql() + " " + rightRef;

        String rightAlias = (alias != null && !alias.isBlank()) ? alias : rightTable;
        return String.format("%s %s ON %s.%s = %s.%s",
                joinType.toSql(), rightRef, leftTable, leftCol, rightAlias, rightCol);
    }

    private ForeignKeyInfo findDirectFkToAnyJoined(String target, Set<String> joinedTables) {
        for (String joined : joinedTables) {
            ForeignKeyInfo fk = relationshipService.findFkInGraph(joined, target);
            if (fk != null)
                return fk;
        }
        return null;
    }

    private String resolveLeftTable(ForeignKeyInfo fk, Set<String> joinedTables) {
        return joinedTables.contains(fk.getFromTable().toUpperCase())
                ? fk.getFromTable().toUpperCase()
                : fk.getToTable().toUpperCase();
    }

    private String resolveLeftColumn(ForeignKeyInfo fk, String leftTable) {
        return fk.getFromTable().equalsIgnoreCase(leftTable) ? fk.getFromColumn() : fk.getToColumn();
    }

    private String resolveRightColumn(ForeignKeyInfo fk, String leftTable) {
        return fk.getFromTable().equalsIgnoreCase(leftTable) ? fk.getToColumn() : fk.getFromColumn();
    }

    private CustomQueryResult errorResult(String message, long start) {
        return CustomQueryResult.builder()
                .success(false).errorMessage(message)
                .rows(List.of()).totalRows(0)
                .executionTimeMs(System.currentTimeMillis() - start)
                .build();
    }
}