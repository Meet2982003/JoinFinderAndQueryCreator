package com.mt.fk.model;

import lombok.AllArgsConstructor;
import lombok.Data;

import java.util.List;

/**
 * Internal graph node used during BFS/DFS path finding.
 * Tracks the current table, the path taken to reach it,
 * and the FK hops along the way.
 */
@Data
@AllArgsConstructor
public class TableNode {
    private String currentTable;
    private List<String> pathSoFar; // table names visited
    private List<ForeignKeyInfo> hopsSoFar; // FK steps taken
}
