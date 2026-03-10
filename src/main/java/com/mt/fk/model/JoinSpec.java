package com.mt.fk.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Specifies exactly how ONE table should be joined to the query.
 *
 * The user sends one JoinSpec per table they want to bring in.
 *
 * Examples:
 * { "table": "USERS", "joinType": "INNER" }
 * { "table": "DEPARTMENTS", "joinType": "LEFT" }
 * { "table": "LOCATIONS", "joinType": "LEFT" }
 *
 * Optional overrides (if null, FK is auto-detected):
 * { "table": "USERS", "joinType": "LEFT",
 * "onLeftTable": "ORDERS", "onLeftColumn": "user_id",
 * "onRightColumn": "id" }
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class JoinSpec {

    /** Table to join */
    private String table;

    /** JOIN type to use. Defaults to INNER if null. */
    @Builder.Default
    private JoinType joinType = JoinType.INNER;

    /**
     * Optional: explicitly name which already-joined table this joins FROM.
     * If null, the service auto-detects the best FK link.
     */
    private String onLeftTable;

    /**
     * Optional: override the left-side join column.
     * If null, auto-detected from FK metadata.
     */
    private String onLeftColumn;

    /**
     * Optional: override the right-side join column.
     * If null, auto-detected from FK metadata.
     */
    private String onRightColumn;

    /**
     * Optional: alias for this table in the query (e.g. "u" for USERS).
     * If null, table name is used as-is.
     */
    private String alias;
}
