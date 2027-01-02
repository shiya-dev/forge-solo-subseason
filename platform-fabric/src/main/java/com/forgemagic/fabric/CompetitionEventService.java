package com.forgemagic.fabric;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;
import java.util.UUID;

/**
 * Persistent event membership and return-point ledger.
 *
 * The Fabric adapter captures/restores the actual Minecraft player state. This
 * class guarantees that the opaque snapshot is written before a player is
 * admitted and remains available across server restarts until restoration is
 * acknowledged.
 */
public final class CompetitionEventService {
    public enum EventType { PVP, BUILDING }
    public enum MemberState { SPECTATOR, PVP_QUEUED, PVP_ACTIVE, PVP_ADVANCED, BUILDER }

    private final Path file;
    private final Map<UUID, Member> members = new LinkedHashMap<>();
    private boolean open;
    private EventType eventType;
    private String bracketSnapshot = "";

    public CompetitionEventService(Path file) {
        this.file = Objects.requireNonNull(file, "file");
        load();
    }

    public synchronized void open(EventType type) {
        if (open) throw new IllegalStateException("A competition event is already open.");
        eventType = Objects.requireNonNull(type, "type");
        open = true;
        persist();
    }

    /** Snapshot must be captured before teleporting or changing the player's state. */
    public synchronized void admit(UUID playerId, String snapshot, MemberState initialState) {
        requireOpen();
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(initialState, "initialState");
        if (snapshot.isBlank()) throw new IllegalArgumentException("Player snapshot cannot be blank.");
        if (members.containsKey(playerId)) throw new IllegalStateException("Player is already registered in this event.");
        members.put(playerId, new Member(snapshot, initialState));
        persist();
    }

    public synchronized void setState(UUID playerId, MemberState state) {
        Member member = requireMember(playerId);
        member.state = Objects.requireNonNull(state, "state");
        persist();
    }

    public synchronized Optional<MemberView> member(UUID playerId) {
        Member member = members.get(playerId);
        return member == null ? Optional.empty()
                : Optional.of(new MemberView(playerId, member.snapshot, member.state));
    }

    public synchronized Map<UUID, MemberView> members() {
        Map<UUID, MemberView> result = new LinkedHashMap<>();
        members.forEach((id, member) -> result.put(id, new MemberView(id, member.snapshot, member.state)));
        return Map.copyOf(result);
    }

    /** Return snapshot is removed only after the adapter confirms restoration succeeded. */
    public synchronized void acknowledgeRestored(UUID playerId) {
        if (members.remove(playerId) != null) persist();
    }

    /** Closing is operator-controlled; it does not happen when the PvP queue empties. */
    public synchronized Map<UUID, MemberView> closeForRestoration() {
        open = false;
        persist();
        return members();
    }

    /** Stores an opaque, validated bracket snapshot alongside player recovery records. */
    public synchronized void setBracketSnapshot(String snapshot) {
        bracketSnapshot = snapshot == null ? "" : snapshot;
        persist();
    }

    public synchronized Optional<String> bracketSnapshot() {
        return bracketSnapshot.isBlank() ? Optional.empty() : Optional.of(bracketSnapshot);
    }

    public synchronized boolean isOpen() { return open; }
    public synchronized Optional<EventType> eventType() { return Optional.ofNullable(eventType); }

    private Member requireMember(UUID playerId) {
        Member member = members.get(Objects.requireNonNull(playerId, "playerId"));
        if (member == null) throw new IllegalArgumentException("Player is not registered in this event.");
        return member;
    }

    private void requireOpen() {
        if (!open) throw new IllegalStateException("No competition event is open.");
    }

    private void load() {
        if (!Files.isRegularFile(file)) return;
        Properties data = new Properties();
        try (InputStream input = Files.newInputStream(file)) {
            data.load(input);
            open = Boolean.parseBoolean(data.getProperty("event.open", "false"));
            String type = data.getProperty("event.type", "");
            if (!type.isBlank()) eventType = EventType.valueOf(type);
            String savedBracket = data.getProperty("event.bracket", "");
            if (!savedBracket.isBlank()) {
                bracketSnapshot = new String(Base64.getDecoder().decode(savedBracket),
                        java.nio.charset.StandardCharsets.UTF_8);
            }
            int count = Integer.parseInt(data.getProperty("members.count", "0"));
            for (int i = 0; i < count; i++) {
                String prefix = "member." + i + ".";
                UUID id = UUID.fromString(data.getProperty(prefix + "uuid"));
                String snapshot = new String(Base64.getDecoder().decode(data.getProperty(prefix + "snapshot")),
                        java.nio.charset.StandardCharsets.UTF_8);
                MemberState state = MemberState.valueOf(data.getProperty(prefix + "state"));
                members.put(id, new Member(snapshot, state));
            }
        } catch (IOException | RuntimeException exception) {
            // Fail closed: never discard a possibly recoverable return record.
            open = false;
            throw new IllegalStateException("Unable to load competition recovery data from " + file, exception);
        }
    }

    private void persist() {
        Properties data = new Properties();
        data.setProperty("event.open", Boolean.toString(open));
        data.setProperty("event.type", eventType == null ? "" : eventType.name());
        if (!bracketSnapshot.isBlank()) {
            data.setProperty("event.bracket", Base64.getEncoder().encodeToString(
                    bracketSnapshot.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        }
        data.setProperty("members.count", Integer.toString(members.size()));
        int index = 0;
        for (Map.Entry<UUID, Member> entry : members.entrySet()) {
            String prefix = "member." + index++ + ".";
            data.setProperty(prefix + "uuid", entry.getKey().toString());
            data.setProperty(prefix + "snapshot", Base64.getEncoder().encodeToString(
                    entry.getValue().snapshot.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            data.setProperty(prefix + "state", entry.getValue().state.name());
        }
        try {
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) Files.createDirectories(parent);
            Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
            try (OutputStream output = Files.newOutputStream(temporary)) {
                data.store(output, "Forge competition event recovery");
            }
            try {
                Files.move(temporary, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException ignored) {
                Files.move(temporary, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException exception) {
            throw new IllegalStateException("Unable to persist competition recovery data to " + file, exception);
        }
    }

    public record MemberView(UUID playerId, String snapshot, MemberState state) { }

    private static final class Member {
        private final String snapshot;
        private MemberState state;
        private Member(String snapshot, MemberState state) {
            this.snapshot = snapshot;
            this.state = state;
        }
    }
}
