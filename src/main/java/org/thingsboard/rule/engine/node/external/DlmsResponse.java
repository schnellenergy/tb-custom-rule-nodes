/**
 * Copyright © 2018-2025 The Thingsboard Authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.thingsboard.rule.engine.node.external;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * DTO (Data Transfer Object) for DLMS downlink response.
 * Returned by DlmsExecutor after DLMS operation completes.
 *
 * Flows: SmartMeter → DlmsExecutor → DlmsResponse → TbDlmsDownlinkNode → RuleChain
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class DlmsResponse {

    /**
     * Five-argument constructor kept for existing callers. Rows default to null.
     */
    public DlmsResponse(boolean success, String responseCode, String data, String errorMessage, long durationMs) {
        this.success = success;
        this.responseCode = responseCode;
        this.data = data;
        this.errorMessage = errorMessage;
        this.durationMs = durationMs;
    }

    // ===== Success/Failure Status =====
    /** Operation success flag: true if meter responded successfully, false otherwise */
    private boolean success;

    /** Meter response code (e.g., "0" for success, "ERROR" for failure) */
    private String responseCode;

    // ===== Response Data =====
    /** Meter data (populated for READ operations, null for WRITE/ACTION operations) */
    private String data;

    /** Error message (populated if success=false) */
    private String errorMessage;

    // ===== Metadata =====
    /** Total operation duration in milliseconds */
    private long durationMs;

    /**
     * Typed rows for READ-RANGE: each row is a list of cells, with numbers kept as numbers
     * and dates as epoch milliseconds. Null for other actions.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private List<List<Object>> rows;

    /**
     * Helper method to check if operation succeeded
     */
    public boolean isSuccess() {
        return success;
    }

    /**
     * Helper method to get data or error message.
     * Ignored by JSON: it repeats "data", which doubled every message sent to the rule chain.
     */
    @JsonIgnore
    public String getResult() {
        return success ? data : errorMessage;
    }
}
