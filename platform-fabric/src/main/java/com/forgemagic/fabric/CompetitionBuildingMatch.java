package com.forgemagic.fabric;

import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Timed ten-minute building round; judging and event closure remain operator-controlled. */
public final class CompetitionBuildingMatch {
    public static final long DURATION_MILLIS = 10 * 60 * 1000L;

    private final Set<UUID> builders;
    private final long endsAt;
    private boolean finished;

    private CompetitionBuildingMatch(Set<UUID> builders, long startedAtMillis) {
        this(builders, startedAtMillis, false);
    }

    private CompetitionBuildingMatch(Set<UUID> builders, long startedAtMillis, boolean restore) {
        this.builders = Set.copyOf(builders);
        this.endsAt = restore ? Math.addExact(startedAtMillis, DURATION_MILLIS)
                : Math.addExact(startedAtMillis, DURATION_MILLIS);
    }

    public static CompetitionBuildingMatch restore(Set<UUID> selectedBuilders, long endsAtMillis) {
        Objects.requireNonNull(selectedBuilders, "selectedBuilders");
        Set<UUID> builders = new LinkedHashSet<>(selectedBuilders);
        if (builders.isEmpty() || builders.contains(null)) {
            throw new IllegalArgumentException("Persisted building round has no valid builders.");
        }
        return new CompetitionBuildingMatch(builders, endsAtMillis - DURATION_MILLIS, true);
    }

    public static CompetitionBuildingMatch start(Set<UUID> selectedBuilders, long startedAtMillis) {
        Objects.requireNonNull(selectedBuilders, "selectedBuilders");
        Set<UUID> builders = new LinkedHashSet<>(selectedBuilders);
        if (builders.isEmpty() || builders.contains(null)) {
            throw new IllegalArgumentException("Select at least one valid builder.");
        }
        return new CompetitionBuildingMatch(builders, startedAtMillis);
    }

    /** Returns true once when the ten-minute round expires. */
    public synchronized boolean tick(long nowMillis) {
        if (finished || nowMillis < endsAt) return false;
        finished = true;
        return true;
    }

    /** Operator can end the building round early, but not the overall event. */
    public synchronized boolean finishEarly() {
        if (finished) return false;
        finished = true;
        return true;
    }

    public Set<UUID> builders() { return builders; }
    public long endsAt() { return endsAt; }
    public synchronized boolean isFinished() { return finished; }
}
