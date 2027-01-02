package com.forgemagic.fabric;

import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class CompetitionBuildingMatchTest {
    @Test
    void buildingRoundRunsForTenMinutesAndEndsOnce() {
        UUID builderA = UUID.randomUUID();
        UUID builderB = UUID.randomUUID();
        var match = CompetitionBuildingMatch.start(Set.of(builderA, builderB), 1_000L);

        assertEquals(Set.of(builderA, builderB), match.builders());
        assertFalse(match.tick(match.endsAt() - 1));
        assertTrue(match.tick(match.endsAt()));
        assertTrue(match.isFinished());
        assertFalse(match.tick(match.endsAt() + 1));
    }

    @Test
    void operatorCanFinishBuildingRoundEarly() {
        var match = CompetitionBuildingMatch.start(Set.of(UUID.randomUUID()), 0L);
        assertTrue(match.finishEarly());
        assertFalse(match.finishEarly());
        assertFalse(match.tick(match.endsAt()));
    }

    @Test
    void restoredRoundKeepsOriginalDeadline() {
        UUID builder = UUID.randomUUID();
        long originalEnd = 600_000L;
        var restored = CompetitionBuildingMatch.restore(Set.of(builder), originalEnd);
        assertEquals(originalEnd, restored.endsAt());
        assertFalse(restored.tick(originalEnd - 1));
        assertTrue(restored.tick(originalEnd));
    }

    @Test
    void requiresAtLeastOneBuilder() {
        assertThrows(IllegalArgumentException.class,
                () -> CompetitionBuildingMatch.start(Set.of(), 0L));
    }
}
