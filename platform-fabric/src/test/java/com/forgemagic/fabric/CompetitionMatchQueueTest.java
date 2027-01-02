package com.forgemagic.fabric;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class CompetitionMatchQueueTest {
    @Test
    void onlyOneMatchCanBePreparedAndOperatorCanStartEarly() {
        List<UUID> players = List.of(UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID());
        CompetitionMatchQueue queue = new CompetitionMatchQueue(CompetitionBracket.create(players));

        var first = queue.prepareNext(1_000L).orElseThrow();
        assertEquals(CompetitionMatchQueue.Phase.PREPARING, first.phase());
        assertThrows(IllegalStateException.class, () -> queue.prepareNext(2_000L));

        var fighting = queue.startImmediately();
        assertEquals(CompetitionMatchQueue.Phase.FIGHTING, fighting.phase());
        assertThrows(IllegalStateException.class, () -> queue.startImmediately());

        var result = queue.finish(first.playerA());
        assertEquals(first.playerA(), result.winner());
        assertEquals(first.playerB(), result.loser());
        assertEquals(CompetitionMatchQueue.Phase.IDLE, queue.phase());
    }

    @Test
    void preparationAutomaticallyStartsAfterTenMinutes() {
        var players = List.of(UUID.randomUUID(), UUID.randomUUID());
        var queue = new CompetitionMatchQueue(CompetitionBracket.create(players));

        queue.prepareNext(5_000L);
        assertTrue(queue.tick(5_000L + CompetitionMatchQueue.PREPARATION_MILLIS - 1).isEmpty());
        assertEquals(CompetitionMatchQueue.Phase.PREPARING, queue.phase());
        assertEquals(CompetitionMatchQueue.Phase.FIGHTING,
                queue.tick(5_000L + CompetitionMatchQueue.PREPARATION_MILLIS).orElseThrow().phase());
    }

    @Test
    void losersAreExcludedAndChampionIsDetected() {
        var players = List.of(UUID.randomUUID(), UUID.randomUUID());
        var queue = new CompetitionMatchQueue(CompetitionBracket.create(players));
        var match = queue.prepareNext(0).orElseThrow();
        queue.startImmediately();
        var result = queue.finish(match.playerB());

        assertEquals(match.playerA(), result.loser());
        assertTrue(result.tournamentComplete());
        assertEquals(match.playerB(), queue.champion().orElseThrow());
        assertEquals(CompetitionMatchQueue.Phase.COMPLETE, queue.phase());
    }
}
