package com.forgemagic.fabric;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class CompetitionEventServiceTest {
    @TempDir Path directory;

    @Test
    void admissionIsPersistedBeforePlayerStateCanBeChanged() {
        Path file = directory.resolve("competition.properties");
        UUID player = UUID.randomUUID();
        CompetitionEventService service = new CompetitionEventService(file);

        service.open(CompetitionEventService.EventType.PVP);
        service.admit(player, "captured-player-state", CompetitionEventService.MemberState.PVP_QUEUED);

        CompetitionEventService recovered = new CompetitionEventService(file);
        assertTrue(recovered.isOpen());
        assertEquals(CompetitionEventService.EventType.PVP, recovered.eventType().orElseThrow());
        var member = recovered.member(player).orElseThrow();
        assertEquals("captured-player-state", member.snapshot());
        assertEquals(CompetitionEventService.MemberState.PVP_QUEUED, member.state());
    }

    @Test
    void returnRecordSurvivesEventCloseUntilRestorationIsAcknowledged() {
        Path file = directory.resolve("competition.properties");
        UUID player = UUID.randomUUID();
        CompetitionEventService service = new CompetitionEventService(file);
        service.open(CompetitionEventService.EventType.BUILDING);
        service.admit(player, "original-world-and-inventory", CompetitionEventService.MemberState.BUILDER);

        service.closeForRestoration();
        CompetitionEventService recovered = new CompetitionEventService(file);
        assertFalse(recovered.isOpen());
        assertTrue(recovered.member(player).isPresent());

        recovered.acknowledgeRestored(player);
        assertTrue(new CompetitionEventService(file).member(player).isEmpty());
    }

    @Test
    void tournamentProgressSnapshotSurvivesRestart() {
        Path file = directory.resolve("competition.properties");
        var service = new CompetitionEventService(file);
        service.open(CompetitionEventService.EventType.PVP);
        service.setBracketSnapshot("serialized-bracket-progress");
        var recovered = new CompetitionEventService(file);
        assertEquals("serialized-bracket-progress", recovered.bracketSnapshot().orElseThrow());
    }

    @Test
    void duplicateAdmissionAndUnknownPlayersAreRejected() {
        var service = new CompetitionEventService(directory.resolve("competition.properties"));
        UUID player = UUID.randomUUID();
        service.open(CompetitionEventService.EventType.PVP);
        service.admit(player, "snapshot", CompetitionEventService.MemberState.SPECTATOR);
        assertThrows(IllegalStateException.class,
                () -> service.admit(player, "other", CompetitionEventService.MemberState.SPECTATOR));
        assertThrows(IllegalArgumentException.class,
                () -> service.setState(UUID.randomUUID(), CompetitionEventService.MemberState.SPECTATOR));
    }
}
