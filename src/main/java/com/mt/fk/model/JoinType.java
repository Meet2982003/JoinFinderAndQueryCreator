package com.mt.fk.model;

/**
 * All supported SQL JOIN types.
 *
 * INNER – only rows with a match on BOTH sides
 * LEFT – all rows from left table, NULLs for unmatched right rows
 * RIGHT – all rows from right table, NULLs for unmatched left rows
 * FULL_OUTER – all rows from both sides, NULLs where no match
 * CROSS – cartesian product (no ON condition needed)
 *
 * Use LEFT when you want parent rows even if child rows don't exist.
 * Use INNER (default) when you only want complete matched data.
 */
public enum JoinType {

    INNER("INNER JOIN"),
    LEFT("LEFT JOIN"),
    RIGHT("RIGHT JOIN"),
    FULL_OUTER("FULL OUTER JOIN"),
    CROSS("CROSS JOIN");

    private final String sql;

    JoinType(String sql) {
        this.sql = sql;
    }

    /** Returns the SQL keyword string, e.g. "LEFT JOIN" */
    public String toSql() {
        return sql;
    }
}
