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
