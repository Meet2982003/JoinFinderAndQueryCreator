package com.mt.fk.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;

/**
 * Response returned by POST /api/relationships/query
 *
 * Contains:
 * - The SQL that was actually executed (for transparency / debugging)
 * - Join steps that were resolved (including auto-detected FK paths)
 * - The data rows
 * - Execution metadata
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CustomQueryResult {

    /** The SQL string that was built and executed */
    private String generatedSql;

    /** Step-by-step log of how each JOIN was resolved */
    private List<JoinResolutionStep> joinResolutionSteps;

    /** The actual data rows */
    private List<Map<String, Object>> rows;

    /** How many rows came back */
    private int totalRows;

    /** Whether execution succeeded */
    private boolean success;

    /** Error message if success=false */
    private String errorMessage;

    /** Execution time in milliseconds */
    private long executionTimeMs;
}
