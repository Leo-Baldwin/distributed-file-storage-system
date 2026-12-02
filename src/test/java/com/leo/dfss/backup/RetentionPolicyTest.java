package com.leo.dfss.backup;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.*;

class RetentionPolicyTest {

    private static final ZoneId UTC = ZoneOffset.UTC;

    private static RetentionPolicy.Snapshot at(String id, String isoLocal) {
        return new RetentionPolicy.Snapshot(id, LocalDateTime.parse(isoLocal).toInstant(ZoneOffset.UTC).toEpochMilli());
    }

    /** Two snapshots a day (09:00 and 21:00) from 2026-01-01 for {@code days} days. */
    private static List<RetentionPolicy.Snapshot> twiceDaily(int days) {
        List<RetentionPolicy.Snapshot> list = new ArrayList<>();
        LocalDateTime start = LocalDateTime.parse("2026-01-01T09:00");
        for (int d = 0; d < days; d++) {
            LocalDateTime day = start.plusDays(d);
            list.add(at("d" + d + "am", day.toString()));
            list.add(at("d" + d + "pm", day.plusHours(12).toString()));
        }
        return list;
    }

    @Test
    void keepLast_keepsTheNewest() {
        assertEquals(Set.of("d9pm", "d9am", "d8pm"), new RetentionPolicy(3, 0, 0, 0, 0).keep(twiceDaily(10), UTC));
    }

    @Test
    void keepDaily_keepsTheNewestOfEachOfTheLastDays() {
        assertEquals(Set.of("d9pm", "d8pm", "d7pm"), new RetentionPolicy(0, 3, 0, 0, 0).keep(twiceDaily(10), UTC));
    }

    @Test
    void periodsWithoutASnapshot_dontCount() {
        List<RetentionPolicy.Snapshot> gappy = List.of(at("jan1", "2026-01-01T12:00"), at("jan5", "2026-01-05T12:00"),
                at("jan9", "2026-01-09T12:00"));
        assertEquals(Set.of("jan9", "jan5", "jan1"), new RetentionPolicy(0, 3, 0, 0, 0).keep(gappy, UTC));
    }

    @Test
    void rulesCombine_aSnapshotIsKeptIfAnyRuleKeepsIt() {
        // 90 days, twice a day: 7 daily + 4 weekly + 3 monthly, overlapping
        Set<String> kept = new TreeSet<>(new RetentionPolicy(1, 7, 4, 3, 0).keep(twiceDaily(90), UTC));
        // daily: the evenings of days 83-89 (Mar 25-31). weekly: Mar 31 2026 is a Tuesday, so the newest of
        // the last 4 ISO weeks are Mar 31, Sun Mar 29, Sun Mar 22, Sun Mar 15 (days 89, 88, 80, 73).
        // monthly: the newest of March, February, January (days 89, 58, 30)
        assertEquals(new TreeSet<>(List.of("d89pm", "d88pm", "d87pm", "d86pm", "d85pm", "d84pm", "d83pm",
                "d80pm", "d73pm", "d58pm", "d30pm")), kept);
    }

    @Test
    void periodsFollowTheGivenTimeZone() {
        // 12:00 and 16:00 UTC on Jan 1 are one UTC day, but 21:00 Jan 1 and 01:00 Jan 2 in Tokyo
        List<RetentionPolicy.Snapshot> s = List.of(at("a", "2026-01-01T12:00"), at("b", "2026-01-01T16:00"));
        assertEquals(Set.of("b"), new RetentionPolicy(0, 2, 0, 0, 0).keep(s, UTC), "one day in UTC: its newest");
        assertEquals(Set.of("a", "b"), new RetentionPolicy(0, 2, 0, 0, 0).keep(s, ZoneId.of("Asia/Tokyo")),
                "two days in Tokyo: the newest of each");
    }

    @Test
    void aPolicyThatKeepsNothing_isRefused() {
        assertTrue(new RetentionPolicy(0, 0, 0, 0, 0).isEmpty());
        assertThrows(IllegalStateException.class, () -> new RetentionPolicy(0, 0, 0, 0, 0).keep(twiceDaily(2), UTC));
    }
}
