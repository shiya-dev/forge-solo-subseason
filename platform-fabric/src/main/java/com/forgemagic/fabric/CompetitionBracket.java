package com.forgemagic.fabric;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Server-side single-elimination bracket. Entrants and byes are randomized once
 * when the bracket is created; later rounds are formed only from match winners.
 */
public final class CompetitionBracket {
    private final List<Round> rounds = new ArrayList<>();
    private final int entrantCount;
    private UUID champion;

    private CompetitionBracket(List<UUID> entrants) {
        entrantCount = entrants.size();
        int bracketSize = 1;
        while (bracketSize < entrantCount) bracketSize <<= 1;

        List<UUID> shuffled = new ArrayList<>(entrants);
        Collections.shuffle(shuffled);

        int byeCount = bracketSize - entrantCount;
        List<Match> opening = new ArrayList<>(bracketSize / 2);
        int index = 0;
        int matchNumber = 1;

        // A bye occupies one side of a pairing. The remaining entrants fight
        // in the opening round; no pairing can contain two byes.
        for (int i = 0; i < byeCount; i++) {
            opening.add(new Match("R1-M" + matchNumber++, 1, shuffled.get(index++), null));
        }
        while (index < shuffled.size()) {
            UUID first = shuffled.get(index++);
            UUID second = shuffled.get(index++);
            opening.add(new Match("R1-M" + matchNumber++, 1, first, second));
        }

        rounds.add(new Round(1, opening));
        resolveCompletedRound();
    }

    /** Restores a previously captured bracket without rerandomizing its pairings. */
    public static CompetitionBracket restore(Snapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot");
        int size = snapshot.entrantCount();
        if (size != 2 && size != 4 && size != 6 && size != 8 && size != 10) {
            throw new IllegalArgumentException("Invalid persisted entrant count.");
        }
        if (snapshot.rounds().isEmpty()) throw new IllegalArgumentException("Persisted bracket has no rounds.");

        CompetitionBracket bracket = new CompetitionBracket(size);
        int expectedRound = 1;
        Set<UUID> openingPlayers = new HashSet<>();
        Set<String> matchIds = new HashSet<>();
        List<RoundView> savedRounds = snapshot.rounds();
        for (int roundIndex = 0; roundIndex < savedRounds.size(); roundIndex++) {
            RoundView view = Objects.requireNonNull(savedRounds.get(roundIndex), "round");
            if (view.number() != expectedRound++ || view.matches().isEmpty()) {
                throw new IllegalArgumentException("Persisted bracket rounds are out of order.");
            }
            List<Match> matches = new ArrayList<>();
            for (MatchView matchView : view.matches()) {
                if (matchView == null || matchView.playerA() == null
                        || matchView.round() != view.number()
                        || matchView.id() == null || !matchIds.add(matchView.id())) {
                    throw new IllegalArgumentException("Persisted bracket contains an invalid match.");
                }
                if (matchView.playerB() == null && !matchView.playerA().equals(matchView.winner())) {
                    throw new IllegalArgumentException("Persisted bye is not resolved to its entrant.");
                }
                if (matchView.playerB() != null && matchView.playerA().equals(matchView.playerB())) {
                    throw new IllegalArgumentException("Persisted match repeats a player.");
                }
                if (matchView.winner() != null && !matchView.winner().equals(matchView.playerA())
                        && !matchView.winner().equals(matchView.playerB())) {
                    throw new IllegalArgumentException("Persisted winner is not in the match.");
                }
                if (roundIndex == 0) {
                    if (!openingPlayers.add(matchView.playerA())
                            || (matchView.playerB() != null && !openingPlayers.add(matchView.playerB()))) {
                        throw new IllegalArgumentException("Persisted opening round repeats an entrant.");
                    }
                }
                Match match = new Match(matchView.id(), matchView.round(), matchView.playerA(), matchView.playerB());
                match.winner = matchView.winner();
                matches.add(match);
            }
            bracket.rounds.add(new Round(view.number(), matches));
        }
        if (openingPlayers.size() != size) throw new IllegalArgumentException("Persisted entrant count does not match its opening round.");

        for (int i = 1; i < bracket.rounds.size(); i++) {
            List<UUID> previousWinners = bracket.rounds.get(i - 1).matches.stream()
                    .map(match -> match.winner).toList();
            if (previousWinners.stream().anyMatch(Objects::isNull)) {
                throw new IllegalArgumentException("A later round exists before its previous round is complete.");
            }
            Set<UUID> expected = new HashSet<>(previousWinners);
            Set<UUID> actual = new HashSet<>();
            for (Match match : bracket.rounds.get(i).matches) {
                actual.add(match.playerA);
                if (match.playerB != null) actual.add(match.playerB);
            }
            if (!expected.equals(actual) || actual.size() != expected.size()) {
                throw new IllegalArgumentException("Persisted round does not contain exactly the previous round's winners.");
            }
        }

        Round last = bracket.rounds.getLast();
        if (snapshot.champion() != null) {
            if (last.matches.size() != 1 || last.matches.getFirst().winner == null
                    || !snapshot.champion().equals(last.matches.getFirst().winner)) {
                throw new IllegalArgumentException("Persisted champion does not match the final result.");
            }
            bracket.champion = snapshot.champion();
        } else if (last.matches.stream().noneMatch(match -> !match.isBye() && match.winner == null)) {
            throw new IllegalArgumentException("Persisted incomplete bracket has no pending match.");
        }
        return bracket;
    }

    private CompetitionBracket(int entrantCount) {
        this.entrantCount = entrantCount;
    }

    public synchronized Snapshot snapshot() {
        return new Snapshot(entrantCount, rounds(), champion);
    }

    public record Snapshot(int entrantCount, List<RoundView> rounds, UUID champion) {
        public Snapshot {
            rounds = List.copyOf(rounds);
        }
    }

    public static CompetitionBracket create(List<UUID> entrants) {
        Objects.requireNonNull(entrants, "entrants");
        int size = entrants.size();
        if (size != 2 && size != 4 && size != 6 && size != 8 && size != 10) {
            throw new IllegalArgumentException("Tournament requires 2, 4, 6, 8, or 10 players.");
        }
        Set<UUID> unique = new HashSet<>(entrants);
        if (unique.size() != size || unique.contains(null)) {
            throw new IllegalArgumentException("Entrants must be unique, non-null players.");
        }
        return new CompetitionBracket(entrants);
    }

    /** Returns the next unresolved fight in the current round, or empty if complete. */
    public synchronized Optional<MatchView> nextMatch() {
        if (champion != null) return Optional.empty();
        Round current = rounds.get(rounds.size() - 1);
        return current.matches.stream()
                .filter(match -> !match.isBye() && match.winner == null)
                .findFirst()
                .map(Match::view);
    }

    /** Records a winner only if they are one of the two players in that match. */
    public synchronized void recordWinner(String matchId, UUID winner) {
        Objects.requireNonNull(matchId, "matchId");
        Objects.requireNonNull(winner, "winner");
        if (champion != null) throw new IllegalStateException("Tournament is already complete.");

        Round current = rounds.get(rounds.size() - 1);
        Match match = current.matches.stream()
                .filter(candidate -> candidate.id.equals(matchId))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Match is not in the current round."));
        if (match.isBye() || match.winner != null) {
            throw new IllegalStateException("Match is not awaiting a result.");
        }
        Match expected = current.matches.stream()
                .filter(candidate -> !candidate.isBye() && candidate.winner == null)
                .findFirst().orElseThrow();
        if (expected != match) {
            throw new IllegalStateException("Matches must be completed sequentially.");
        }
        if (!winner.equals(match.playerA) && !winner.equals(match.playerB)) {
            throw new IllegalArgumentException("Winner must be a player in this match.");
        }

        match.winner = winner;
        resolveCompletedRound();
    }

    private void resolveCompletedRound() {
        Round current = rounds.get(rounds.size() - 1);
        if (current.matches.stream().anyMatch(match -> match.winner == null)) return;

        List<UUID> winners = new ArrayList<>(current.matches.stream().map(match -> match.winner).toList());
        // Randomize pairings between rounds too, so byes do not all funnel into
        // the same side of the bracket and no fixed seed position is privileged.
        Collections.shuffle(winners);
        if (winners.size() == 1) {
            champion = winners.get(0);
            return;
        }

        int nextRoundNumber = current.number + 1;
        List<Match> next = new ArrayList<>(winners.size() / 2);
        for (int i = 0; i < winners.size(); i += 2) {
            next.add(new Match("R" + nextRoundNumber + "-M" + (next.size() + 1),
                    nextRoundNumber, winners.get(i), winners.get(i + 1)));
        }
        rounds.add(new Round(nextRoundNumber, next));
    }

    public synchronized List<RoundView> rounds() {
        return rounds.stream().map(Round::view).toList();
    }

    public synchronized Optional<UUID> champion() {
        return Optional.ofNullable(champion);
    }

    public int entrantCount() {
        return entrantCount;
    }

    public synchronized boolean isComplete() {
        return champion != null;
    }

    public synchronized int completedFightCount() {
        return rounds.stream().mapToInt(round -> (int) round.matches.stream()
                .filter(match -> !match.isBye() && match.winner != null).count()).sum();
    }

    public record MatchView(String id, int round, UUID playerA, UUID playerB, UUID winner) {
        public boolean isBye() { return playerB == null; }
        public boolean isComplete() { return winner != null; }
    }

    public record RoundView(int number, List<MatchView> matches) { }

    private static final class Round {
        private final int number;
        private final List<Match> matches;

        private Round(int number, List<Match> matches) {
            this.number = number;
            this.matches = List.copyOf(matches);
        }

        private RoundView view() {
            return new RoundView(number, matches.stream().map(Match::view).toList());
        }
    }

    private static final class Match {
        private final String id;
        private final int round;
        private final UUID playerA;
        private final UUID playerB;
        private UUID winner;

        private Match(String id, int round, UUID playerA, UUID playerB) {
            this.id = id;
            this.round = round;
            this.playerA = playerA;
            this.playerB = playerB;
            if (playerB == null) winner = playerA;
        }

        private boolean isBye() {
            return playerB == null;
        }

        private MatchView view() {
            return new MatchView(id, round, playerA, playerB, winner);
        }
    }
}
