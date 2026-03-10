package com.mt.fk.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;

/**
 * Result returned when you ask: "how are these N tables related to each other?"
 *
 * Contains:
 * - Every direct FK between the given tables
 * - All possible join paths between every pair
 * - The optimal (shortest) join path covering ALL requested tables
 * - Auto-generated SQL for each path
 * - Sample data from the best combined query
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class MultiTableAnalysis {

    /** The tables you asked about */
    private List<String> requestedTables;

    /** Direct FK relationships that exist BETWEEN the requested tables only */
    private List<ForeignKeyInfo> directRelationships;

    /**
     * All paths between every pair of requested tables.
     * Key = "tableA→tableB", Value = list of all paths found (shortest first)
     */
    private Map<String, List<RelationshipPath>> allPathsBetweenPairs;

    /**
     * The single best JOIN query that connects ALL requested tables together
     * (minimum spanning tree of the FK graph over those tables).
     */
    private String optimalCombinedSql;

    /** Ordered list of tables in the optimal combined query */
    private List<String> optimalJoinOrder;

    /** Summary of how all the tables connect */
    private List<String> relationshipSummary;

    /** Sample data from executing the optimal combined SQL */
    private List<Map<String, Object>> sampleData;
}
