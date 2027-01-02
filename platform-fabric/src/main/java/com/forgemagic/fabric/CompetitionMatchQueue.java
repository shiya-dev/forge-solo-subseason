package com.forgemagic.fabric;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Controls the one-at-a-time PvP match queue for a single-elimination event.
 * Minecraft player state changes are deliberately handled by the Fabric
 * integration layer; this class owns only the authoritative match lifecycle.
 */
public final class CompetitionMatchQueue {
    public static final long PREPARATION_MILLIS = 10 * 60 * 1000L;

    public enum Phase { IDLE, PREPARING, FIGHTING, COMPLETE }

    private final CompetitionBracket bracket;
    private Phase phase = Phase.IDLE;
    private CompetitionBracket.MatchView activeMatch;
    private long preparationEndsAt;

    public CompetitionMatchQueue(CompetitionBracket bracket) {
        this.bracket = Objects.requireNonNull(bracket, "bracket");
    }

    /** Selects the next bracket match and gives its two players a ten-minute setup window. */
    public synchronized Optional<MatchState> prepareNext(long nowMillis) {
        if (phase == Phase.PREPARING || phase == Phase.FIGHTING) {
            throw new IllegalStateException("A PvP match is already active.");
        }
        Optional<CompetitionBracket.MatchView> next = bracket.nextMatch();
        if (next.isEmpty()) {
            phase = Phase.COMPLETE;
            activeMatch = null;
            return Optional.empty();
        }
        activeMatch = next.get();
        if (activeMatch.isBye()) {
            throw new IllegalStateException("Bracket byes must be resolved before entering the match queue.");
        }
        phase = Phase.PREPARING;
        preparationEndsAt = Math.addExact(nowMillis, PREPARATION_MILLIS);
        return Optional.of(state());
    }

    /** Operator override: start the prepared fight before its ten-minute timer expires. */
    public synchronized MatchState startImmediately() {
        if (phase != Phase.PREPARING || activeMatch == null) {
            throw new IllegalStateException("There is no match awaiting its start.");
        }
        phase = Phase.FIGHTING;
        return state();
    }

    /** Called by the server tick; starts the fight when the preparation period expires. */
    public synchronized Optional<MatchState> tick(long nowMillis) {
        if (phase == Phase.PREPARING && nowMillis >= preparationEndsAt) {
            phase = Phase.FIGHTING;
            return Optional.of(state());
        }
        return Optional.empty();
    }

    /** Records the result and releases the queue for the next match. */
    public synchronized Result finish(UUID winner) {
        if (phase != Phase.FIGHTING || activeMatch == null) {
            throw new IllegalStateException("There is no active fight to finish.");
        }
        Objects.requireNonNull(winner, "winner");
        if (!winner.equals(activeMatch.playerA()) && !winner.equals(activeMatch.playerB())) {
            throw new IllegalArgumentException("Winner must be one of the active players.");
        }
        UUID loser = winner.equals(activeMatch.playerA()) ? activeMatch.playerB() : activeMatch.playerA();
        String matchId = activeMatch.id();
        bracket.recordWinner(matchId, winner);
        activeMatch = null;
        phase = bracket.isComplete() ? Phase.COMPLETE : Phase.IDLE;
        return new Result(matchId, winner, loser, phase == Phase.COMPLETE);
    }

    public synchronized Phase phase() {
        return phase;
    }

    public synchronized Optional<MatchState> activeMatch() {
        return activeMatch == null ? Optional.empty() : Optional.of(state());
    }

    public synchronized Optional<UUID> champion() {
        return bracket.champion();
    }

    public CompetitionBracket bracket() {
        return bracket;
    }

    private MatchState state() {
        return new MatchState(activeMatch.id(), activeMatch.round(), activeMatch.playerA(),
                activeMatch.playerB(), phase, preparationEndsAt);
    }

    public record MatchState(String matchId, int round, UUID playerA, UUID playerB,
                             Phase phase, long preparationEndsAt) { }

    public record Result(String matchId, UUID winner, UUID loser, boolean tournamentComplete) { }
}
