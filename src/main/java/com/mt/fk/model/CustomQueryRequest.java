package com.mt.fk.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * Request body for POST /api/relationships/query
 *
 * Lets the user fully control:
 * - Which table to start from (baseTable)
 * - Which tables to join and with what JOIN type (joins)
 * - Which columns to SELECT (selectColumns — null means SELECT *)
 * - A WHERE clause (whereClause — injected safely as a string filter)
 * - ORDER BY (orderBy)
 * - Max rows to return (limit)
 *
 * Example request body:
 * {
 * "baseTable": "ORDERS",
 * "joins": [
 * { "table": "USERS", "joinType": "INNER" },
 * { "table": "DEPARTMENTS", "joinType": "LEFT" },
 * { "table": "LOCATIONS", "joinType": "LEFT" }
 * ],
 * "selectColumns": ["ORDERS.id", "USERS.name", "DEPARTMENTS.name",
 * "LOCATIONS.city"],
 * "whereClause": "ORDERS.status = 'DELIVERED'",
 * "orderBy": "ORDERS.placed_at DESC",
 * "limit": 20
 * }
 *
 * The service will:
 * 1. Auto-detect FK between each joined table and any already-joined table
 * 2. Resolve multi-hop paths if there is no direct FK
 * 3. Build and execute the full SQL
 * 4. Return rows + the generated SQL so the user can inspect it
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CustomQueryRequest {

    /** The "root" / "FROM" table */
    private String baseTable;

    /**
     * Ordered list of tables to join, each with its own JOIN type.
     * The service processes them in order, so put parent tables before children.
     */
    private List<JoinSpec> joins;

    /**
     * Columns to include in SELECT.
     * Use "TABLE.column" format to avoid ambiguity.
     * Null or empty → SELECT *
     */
    private List<String> selectColumns;

    /**
     * Raw WHERE clause appended after all JOINs.
     * Example: "ORDERS.status = 'DELIVERED' AND USERS.role_id = 1"
     * Null → no WHERE clause.
     */
    private String whereClause;

    /**
     * ORDER BY clause. Example: "ORDERS.placed_at DESC"
     * Null → no ordering.
     */
    private String orderBy;

    /** Max rows returned. Defaults to 50. */
    @Builder.Default
    private int limit = 50;
}
