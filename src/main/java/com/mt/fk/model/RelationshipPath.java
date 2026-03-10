package com.mt.fk.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * Represents ONE complete join path across multiple tables.
 *
 * Example:
 * orders → users → departments → locations
 *
 * tables = ["orders", "users", "departments", "locations"]
 * hops = [
 * orders.user_id → users.id,
 * users.department_id → departments.id,
 * departments.location_id → locations.id
 * ]
 * generatedSql = "SELECT * FROM orders
 * JOIN users ON orders.user_id = users.id
 * JOIN departments ON users.department_id = departments.id
 * JOIN locations ON departments.location_id = locations.id"
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RelationshipPath {

    /** Ordered list of table names in this path */
    private List<String> tables;

    /** FK hops connecting each consecutive pair of tables */
    private List<ForeignKeyInfo> hops;

    /** Number of JOIN operations (= tables.size() - 1) */
    private int hopCount;

    /** Auto-generated SQL JOIN query for this path */
    private String generatedSql;

    /** Human-readable description */
    private String description;
}
