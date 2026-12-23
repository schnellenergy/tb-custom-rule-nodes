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

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DlmsRangePlannerTest {

    private static final long DAY = 86400L;
    private static final long HOUR = 3600L;
    private static final long FROM = 1790640000L; // 29 Sep 2026 00:00 UTC

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void windowSeconds_mrUsesDays_blockLoadUsesHours() {
        assertEquals(15 * DAY, DlmsRangePlanner.windowSecondsFor(DlmsRangePlanner.MR_OBIS, 15, 12));
        assertEquals(12 * HOUR, DlmsRangePlanner.windowSecondsFor(DlmsRangePlanner.BLOCK_LOAD_OBIS, 15, 12));
    }

    @Test
    void windows_sixtyDaysInFifteenDayWindows_makesFourWindowsEndingAtToTs() {
        long to = FROM + 60 * DAY;

        List<long[]> windows = DlmsRangePlanner.windows(FROM, to, 15 * DAY);

        assertEquals(4, windows.size());
        assertArrayEquals(new long[]{FROM, FROM + 15 * DAY}, windows.get(0));
        assertArrayEquals(new long[]{FROM + 45 * DAY, to}, windows.get(3));
    }

    @Test
    void windows_lastWindowIsShorterWhenRangeIsNotAMultiple() {
        long to = FROM + 20 * DAY;

        List<long[]> windows = DlmsRangePlanner.windows(FROM, to, 15 * DAY);

        assertEquals(2, windows.size());
        assertArrayEquals(new long[]{FROM + 15 * DAY, to}, windows.get(1));
    }

    @Test
    void windows_rangeShorterThanOneWindow_isSingleWindow() {
        List<long[]> windows = DlmsRangePlanner.windows(FROM, FROM + 3 * HOUR, 12 * HOUR);

        assertEquals(1, windows.size());
        assertArrayEquals(new long[]{FROM, FROM + 3 * HOUR}, windows.get(0));
    }

    @Test
    void windows_rejectInvalidRange() {
        assertThrows(IllegalArgumentException.class, () -> DlmsRangePlanner.windows(FROM, FROM, DAY));
        assertThrows(IllegalArgumentException.class, () -> DlmsRangePlanner.windows(FROM, FROM + DAY, 0));
    }

    @Test
    void expectedRows_mrIsOneRowPerDay() {
        assertEquals(60, DlmsRangePlanner.expectedRows(DlmsRangePlanner.MR_OBIS, FROM, FROM + 60 * DAY, null));
    }

    @Test
    void expectedRows_blockLoadDependsOnPhase() {
        long to = FROM + 3 * DAY; // 72 hours
        assertEquals(72, DlmsRangePlanner.expectedRows(DlmsRangePlanner.BLOCK_LOAD_OBIS, FROM, to, "1PH"));
        assertEquals(144, DlmsRangePlanner.expectedRows(DlmsRangePlanner.BLOCK_LOAD_OBIS, FROM, to, "3PH"));
        assertEquals(144, DlmsRangePlanner.expectedRows(DlmsRangePlanner.BLOCK_LOAD_OBIS, FROM, to, null));
    }

    @Test
    void packSlices_keepsEveryRowWholeAndInOrder() throws Exception {
        List<List<Object>> rows = List.of(
            List.of(1L, "SS010297", 4, 107.0),
            List.of(2L, "SS010297", 4, 108.0),
            List.of(3L, "SS010297", 4, 109.0));
        int oneRowBytes = mapper.writeValueAsBytes(rows.get(0)).length + 1;

        // Room for two rows per slice, so three rows make two slices.
        List<List<List<Object>>> slices = DlmsRangePlanner.packSlices(rows, oneRowBytes * 2, mapper);

        assertEquals(2, slices.size());
        assertEquals(2, slices.get(0).size());
        assertEquals(1, slices.get(1).size());
        assertEquals(rows.get(0), slices.get(0).get(0));
        assertEquals(rows.get(2), slices.get(1).get(0));
    }

    @Test
    void packSlices_rowLargerThanLimitGetsItsOwnSlice() throws Exception {
        List<List<Object>> rows = List.of(List.of("a".repeat(500)), List.of("b"));

        List<List<List<Object>>> slices = DlmsRangePlanner.packSlices(rows, 100, mapper);

        assertEquals(2, slices.size());
        assertEquals(1, slices.get(0).size());
    }

    @Test
    void packSlices_emptyWindowStillYieldsOneEmptySlice() throws Exception {
        List<List<List<Object>>> slices = DlmsRangePlanner.packSlices(List.of(), 20000, mapper);

        assertEquals(1, slices.size());
        assertTrue(slices.get(0).isEmpty());
    }
}
