package com.leo.dfss.backup;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.IsoFields;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Which snapshots to keep, by rules like "the newest 3, plus one a day for 7 days, one a week for
 * 4 weeks, one a month for 6 months". Applied separately to each series of snapshots (one host's
 * one folder). A snapshot is kept if any rule keeps it.
 *
 * For a period rule (daily, weekly...), the newest snapshot within each period is the one kept,
 * for the {@code n} most recent periods that have a snapshot (periods with none don't count).
 *
 * @param last    keep the newest {@code last} snapshots
 * @param daily   ... and the newest of each of the last {@code daily} days with a snapshot
 * @param weekly  ... ISO weeks
 * @param monthly ... calendar months
 * @param yearly  ... calendar years
 */
public record RetentionPolicy(int last, int daily, int weekly, int monthly, int yearly) {

    public RetentionPolicy {
        if (last < 0 || daily < 0 || weekly < 0 || monthly < 0 || yearly < 0) {
            throw new IllegalArgumentException("keep counts can't be negative");
        }
    }

    /** @return true if no rule keeps anything (refused: it would forget every snapshot) */
    public boolean isEmpty() {
        return last + daily + weekly + monthly + yearly == 0;
    }

    /** A snapshot in a series: its ID and when it was taken. */
    public record Snapshot(String id, long createdEpochMs) {
    }

    /**
     * @param series one series' snapshots, in any order
     * @param zone   the time zone that decides where days, weeks... begin
     * @return the IDs to keep
     */
    public Set<String> keep(List<Snapshot> series, ZoneId zone) {
        if (isEmpty()) {
            throw new IllegalStateException("A policy that keeps nothing would forget every snapshot");
        }
        List<Snapshot> newestFirst = new ArrayList<>(series);
        newestFirst.sort(Comparator.comparingLong(Snapshot::createdEpochMs).reversed().thenComparing(Snapshot::id));
        Set<String> keep = new HashSet<>();
        for (int i = 0; i < Math.min(last, newestFirst.size()); i++) {
            keep.add(newestFirst.get(i).id());
        }
        keepNewestPerPeriod(newestFirst, daily, zone, t -> t.toLocalDate().toString(), keep);
        keepNewestPerPeriod(newestFirst, weekly, zone,
                t -> t.get(IsoFields.WEEK_BASED_YEAR) + "-W" + t.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR), keep);
        keepNewestPerPeriod(newestFirst, monthly, zone, t -> t.getYear() + "-" + t.getMonthValue(), keep);
        keepNewestPerPeriod(newestFirst, yearly, zone, t -> Integer.toString(t.getYear()), keep);
        return keep;
    }

    private static void keepNewestPerPeriod(List<Snapshot> newestFirst, int periods, ZoneId zone,
                                            Function<ZonedDateTime, String> period, Set<String> keep) {
        Map<String, String> newestInPeriod = new LinkedHashMap<>(); // newest period first
        for (Snapshot s : newestFirst) {
            String p = period.apply(Instant.ofEpochMilli(s.createdEpochMs()).atZone(zone));
            if (!newestInPeriod.containsKey(p)) {
                if (newestInPeriod.size() == periods) break;
                newestInPeriod.put(p, s.id());
            }
        }
        keep.addAll(newestInPeriod.values());
    }
}
