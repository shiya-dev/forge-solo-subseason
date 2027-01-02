package com.forgemagic.fabric;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class CompetitionBracketTest {
    @Test
    void sixPlayersReceiveTwoRandomByesAndPlayFiveFights() {
        assertBracket(6, 5, 2);
    }

    @Test
    void tenPlayersReceiveSixRandomByesAndPlayNineFights() {
        assertBracket(10, 9, 6);
    }

    @Test
    void everyAllowedPlayerCountProducesCorrectFightCount() {
        assertBracket(2, 1, 0);
        assertBracket(4, 3, 0);
        assertBracket(8, 7, 0);
    }

    @Test
    void tenPlayerBracketHasTwoOpeningFightsThenFourQuarterfinals() {
        List<UUID> players = new ArrayList<>();
        for (int i = 0; i < 10; i++) players.add(UUID.randomUUID());
        CompetitionBracket bracket = CompetitionBracket.create(players);

        assertEquals(2, bracket.rounds().getFirst().matches().stream()
                .filter(match -> !match.isBye()).count());
        CompetitionBracket.MatchView match = bracket.nextMatch().orElseThrow();
        bracket.recordWinner(match.id(), match.playerA());
        match = bracket.nextMatch().orElseThrow();
        bracket.recordWinner(match.id(), match.playerA());

        assertEquals(4, bracket.rounds().get(1).matches().size());
        while (bracket.nextMatch().isPresent()) {
            match = bracket.nextMatch().orElseThrow();
            bracket.recordWinner(match.id(), match.playerA());
        }
        assertEquals(2, bracket.rounds().get(2).matches().size());
        assertEquals(1, bracket.rounds().get(3).matches().size());
    }

    @Test
    void restoresPartiallyCompletedBracketWithoutChangingNextMatch() {
        List<UUID> players = new ArrayList<>();
        for (int i = 0; i < 10; i++) players.add(UUID.randomUUID());
        CompetitionBracket original = CompetitionBracket.create(players);
        CompetitionBracket.MatchView first = original.nextMatch().orElseThrow();
        original.recordWinner(first.id(), first.playerB());

        CompetitionBracket restored = CompetitionBracket.restore(original.snapshot());
        assertEquals(original.rounds(), restored.rounds());
        assertEquals(original.nextMatch(), restored.nextMatch());
        assertEquals(original.completedFightCount(), restored.completedFightCount());
    }

    @Test
    void restoresCompletedBracketAndChampion() {
        List<UUID> players = new ArrayList<>();
        for (int i = 0; i < 6; i++) players.add(UUID.randomUUID());
        CompetitionBracket original = CompetitionBracket.create(players);
        while (original.nextMatch().isPresent()) {
            CompetitionBracket.MatchView match = original.nextMatch().orElseThrow();
            original.recordWinner(match.id(), match.playerA());
        }

        CompetitionBracket restored = CompetitionBracket.restore(original.snapshot());
        assertTrue(restored.isComplete());
        assertEquals(original.champion(), restored.champion());
        assertEquals(original.completedFightCount(), restored.completedFightCount());
    }

    @Test
    void rejectsUnsupportedPlayerCountsAndDuplicateEntrants() {
        assertThrows(IllegalArgumentException.class,
                () -> CompetitionBracket.create(List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID())));
        UUID same = UUID.randomUUID();
        assertThrows(IllegalArgumentException.class,
                () -> CompetitionBracket.create(List.of(same, same)));
    }

    private static void assertBracket(int playerCount, int expectedFights, int expectedByes) {
        List<UUID> players = new ArrayList<>();
        for (int i = 0; i < playerCount; i++) players.add(UUID.randomUUID());

        CompetitionBracket bracket = CompetitionBracket.create(players);
        long byes = bracket.rounds().getFirst().matches().stream()
                .filter(CompetitionBracket.MatchView::isBye).count();
        assertEquals(expectedByes, byes);

        while (bracket.nextMatch().isPresent()) {
            CompetitionBracket.MatchView match = bracket.nextMatch().orElseThrow();
            bracket.recordWinner(match.id(), match.playerA());
        }

        assertTrue(bracket.isComplete());
        assertEquals(expectedFights, bracket.completedFightCount());
        assertTrue(players.contains(bracket.champion().orElseThrow()));
    }
}
