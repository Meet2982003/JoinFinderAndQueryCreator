package com.mt.fk.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Describes a single column inside a table.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ColumnInfo {

    private String columnName;
    private String dataType;
    private int columnSize;
    private boolean nullable;
    private boolean primaryKey;
    private String defaultValue;
}
