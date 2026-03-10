package com.mt.fk.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * Represents the full ER graph of the entire schema —
 * every table + every FK relationship.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SchemaGraph {

    private List<String> allTables;
    private List<ForeignKeyInfo> allRelationships;
    private int totalTables;
    private int totalRelationships;
}
