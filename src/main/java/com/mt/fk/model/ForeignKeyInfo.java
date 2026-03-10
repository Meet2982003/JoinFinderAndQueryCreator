package com.mt.fk.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Represents a single foreign key constraint found in the database metadata.
 *
 * Example:
 * orders.user_id → users.id
 * ─────────────────────────────
 * fromTable = "orders"
 * fromColumn = "user_id"
 * toTable = "users"
 * toColumn = "id"
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ForeignKeyInfo {

    /** Table that OWNS the foreign key column */
    private String fromTable;

    /** The FK column in fromTable */
    private String fromColumn;

    /** Table being referenced */
    private String toTable;

    /** Primary key column in toTable */
    private String toColumn;

    /** Constraint name from the DB (may be auto-generated) */
    private String constraintName;

    /** Relationship type derived from cardinality analysis */
    private String relationshipType; // ONE_TO_MANY | MANY_TO_MANY | ONE_TO_ONE
}
