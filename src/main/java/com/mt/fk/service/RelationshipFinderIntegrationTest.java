// package com.mt.fk.service;

// import com.mt.fk.model.*;
// import com.mt.fk.service.CustomQueryBuilderService;
// import com.mt.fk.service.RelationshipFinderService;
// import org.junit.jupiter.api.Test;
// import org.springframework.beans.factory.annotation.Autowired;
// import org.springframework.boot.test.context.SpringBootTest;

// import java.util.List;

// import static org.assertj.core.api.Assertions.assertThat;

// @SpringBootTest
// class RelationshipFinderIntegrationTest {

// @Autowired RelationshipFinderService service;
// @Autowired CustomQueryBuilderService queryBuilder;

// // ── Existing tests ──────────────────────────────────────────────────────

// @Test
// void shouldFindOutgoingFKsForOrdersTable() {
// TableRelationshipResult r = service.analyzeTable("ORDERS");
// assertThat(r.getOutgoingForeignKeys()).isNotEmpty();
// assertThat(r.getOutgoingForeignKeys())
// .anyMatch(fk -> fk.getToTable().equalsIgnoreCase("USERS"));
// }

// @Test
// void shouldDetectOneToOneRelationship() {
// TableRelationshipResult r = service.analyzeTable("INVOICES");
// assertThat(r.getOutgoingForeignKeys())
// .anyMatch(fk -> fk.getToTable().equalsIgnoreCase("ORDERS")
// && fk.getRelationshipType().equals("ONE_TO_ONE"));
// }

// @Test
// void shouldFindMultiplePathsBetweenTables() {
// List<RelationshipPath> paths = service.findAllPaths("ORDERS", "LOCATIONS",
// 6);
// assertThat(paths).isNotEmpty();
// // Each path should start at ORDERS and end at LOCATIONS
// paths.forEach(p -> {
// assertThat(p.getTables().get(0)).isEqualToIgnoringCase("ORDERS");
// assertThat(p.getTables().get(p.getTables().size() -
// 1)).isEqualToIgnoringCase("LOCATIONS");
// });
// // Paths should be sorted shortest first
// for (int i = 1; i < paths.size(); i++) {
// assertThat(paths.get(i).getHopCount()).isGreaterThanOrEqualTo(paths.get(i -
// 1).getHopCount());
// }
// }

// @Test
// void shouldAnalyzeThreeTablesWithAllPairs() {
// MultiTableAnalysis result = service.analyzeMultipleTables(
// List.of("ORDERS", "USERS", "LOCATIONS"), 5);

// assertThat(result.getRequestedTables()).hasSize(3);
// // Should have paths for all 3 pairs: ORDERS-USERS, ORDERS-LOCATIONS,
// USERS-LOCATIONS
// assertThat(result.getAllPathsBetweenPairs()).hasSize(3);
// assertThat(result.getOptimalCombinedSql()).isNotBlank();
// assertThat(result.getOptimalCombinedSql()).containsIgnoringCase("SELECT");
// assertThat(result.getOptimalCombinedSql()).containsIgnoringCase("JOIN");
// }

// // ── Custom JOIN query tests ─────────────────────────────────────────────

// @Test
// void shouldExecuteInnerJoinQuery() {
// CustomQueryRequest req = CustomQueryRequest.builder()
// .baseTable("ORDERS")
// .joins(List.of(
// JoinSpec.builder().table("USERS").joinType(JoinType.INNER).build()
// ))
// .limit(5)
// .build();

// CustomQueryResult result = queryBuilder.executeCustomQuery(req);

// assertThat(result.isSuccess()).isTrue();
// assertThat(result.getGeneratedSql()).containsIgnoringCase("INNER JOIN");
// assertThat(result.getRows()).isNotEmpty();
// assertThat(result.getJoinResolutionSteps()).hasSize(1);
// assertThat(result.getJoinResolutionSteps().get(0).isDirectFk()).isTrue();
// }

// @Test
// void shouldExecuteLeftJoinQuery() {
// CustomQueryRequest req = CustomQueryRequest.builder()
// .baseTable("USERS")
// .joins(List.of(
// JoinSpec.builder().table("ORDERS").joinType(JoinType.LEFT).build()
// ))
// .limit(10)
// .build();

// CustomQueryResult result = queryBuilder.executeCustomQuery(req);

// assertThat(result.isSuccess()).isTrue();
// assertThat(result.getGeneratedSql()).containsIgnoringCase("LEFT JOIN");
// }

// @Test
// void shouldExecuteMultiTableMixedJoins() {
// CustomQueryRequest req = CustomQueryRequest.builder()
// .baseTable("ORDERS")
// .joins(List.of(
// JoinSpec.builder().table("USERS").joinType(JoinType.INNER).build(),
// JoinSpec.builder().table("DEPARTMENTS").joinType(JoinType.LEFT).build(),
// JoinSpec.builder().table("LOCATIONS").joinType(JoinType.LEFT).build()
// ))
// .limit(5)
// .build();

// CustomQueryResult result = queryBuilder.executeCustomQuery(req);

// assertThat(result.isSuccess()).isTrue();
// assertThat(result.getGeneratedSql()).containsIgnoringCase("INNER JOIN");
// assertThat(result.getGeneratedSql()).containsIgnoringCase("LEFT JOIN");
// assertThat(result.getJoinResolutionSteps()).hasSizeGreaterThanOrEqualTo(3);
// }

// @Test
// void shouldExecuteQueryWithSelectColumnsAndWhere() {
// CustomQueryRequest req = CustomQueryRequest.builder()
// .baseTable("ORDERS")
// .joins(List.of(
// JoinSpec.builder().table("USERS").joinType(JoinType.INNER).build()
// ))
// .selectColumns(List.of("ORDERS.id", "ORDERS.status", "USERS.name",
// "USERS.email"))
// .whereClause("ORDERS.status = 'DELIVERED'")
// .orderBy("ORDERS.id DESC")
// .limit(5)
// .build();

// CustomQueryResult result = queryBuilder.executeCustomQuery(req);

// assertThat(result.isSuccess()).isTrue();
// assertThat(result.getGeneratedSql()).contains("ORDERS.id", "USERS.name");
// assertThat(result.getGeneratedSql()).containsIgnoringCase("WHERE");
// assertThat(result.getGeneratedSql()).containsIgnoringCase("ORDER BY");
// }

// @Test
// void shouldPreviewWithoutExecuting() {
// CustomQueryRequest req = CustomQueryRequest.builder()
// .baseTable("ORDERS")
// .joins(List.of(
// JoinSpec.builder().table("USERS").joinType(JoinType.LEFT).build()
// ))
// .limit(10)
// .build();

// CustomQueryResult preview = queryBuilder.previewCustomQuery(req);

// assertThat(preview.getGeneratedSql()).isNotBlank();
// assertThat(preview.getRows()).isEmpty(); // not executed
// }

// @Test
// void shouldResolveMultiHopJoinAutomatically() {
// // ORDERS has no direct FK to LOCATIONS — service should auto-resolve via
// intermediate tables
// CustomQueryRequest req = CustomQueryRequest.builder()
// .baseTable("ORDERS")
// .joins(List.of(
// JoinSpec.builder().table("USERS").joinType(JoinType.INNER).build(),
// JoinSpec.builder().table("LOCATIONS").joinType(JoinType.LEFT).build()
// ))
// .limit(5)
// .build();

// CustomQueryResult result = queryBuilder.executeCustomQuery(req);

// assertThat(result.getGeneratedSql()).isNotBlank();
// assertThat(result.getGeneratedSql()).containsIgnoringCase("LOCATIONS");
// }
// }
