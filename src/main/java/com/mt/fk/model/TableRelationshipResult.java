package com.mt.fk.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;

/**
 * Full relationship report returned by the API for a given table.
 */
@Data
@Builder
public class TableRelationshipResult {

    /** The table you queried */
    private String tableName;

    /** Columns of this table */
    private List<ColumnInfo> columns;

    /**
     * Foreign keys that this table EXPORTS to other tables.
     * e.g. orders.user_id → users.id
     */
    private List<ForeignKeyInfo> outgoingForeignKeys;

    /**
     * Foreign keys in OTHER tables that point back to this table.
     * e.g. orders.user_id → users.id (seen from users perspective)
     */
    private List<ForeignKeyInfo> incomingForeignKeys;

    /**
     * Sample joined data: key = related table name,
     * value = list of row maps (column → value).
     */
    private Map<String, List<Map<String, Object>>> sampleJoinedData;

    /** Human-readable relationship summary */
    private List<String> relationshipSummary;
}
