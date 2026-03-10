package com.mt.fk.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * Documents exactly how one JOIN step was resolved by the service.
 *
 * Shown in the API response so developers can understand what happened,
 * especially when multi-hop paths were inserted automatically.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class JoinResolutionStep {

    /** The table being joined in this step */
    private String joinedTable;

    /** JOIN type used */
    private JoinType joinType;

    /** The table on the left side of the ON clause */
    private String leftTable;

    /** Left column in the ON clause */
    private String leftColumn;

    /** Right column in the ON clause */
    private String rightColumn;

    /**
     * Whether the FK link was a direct FK (true) or
     * resolved through intermediate tables (false).
     */
    private boolean directFk;

    /**
     * If directFk=false, lists intermediate tables that were auto-inserted
     * to bridge the gap between two tables with no direct FK.
     */
    private List<String> intermediateTables;

    /** The SQL fragment this step contributed */
    private String sqlFragment;
}
