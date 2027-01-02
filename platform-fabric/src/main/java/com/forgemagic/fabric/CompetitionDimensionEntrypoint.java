package com.forgemagic.fabric;

import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundSetTitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetSubtitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitlesAnimationPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Server-authoritative building-event and competition-dimension lifecycle. */
public final class CompetitionDimensionEntrypoint implements ModInitializer {
    private static final String DIMENSION_ID = "forge_solo_subseason:competition";
    private static final ResourceKey<Level> DIMENSION_KEY =
            ResourceKey.create(Registries.DIMENSION, Identifier.parse(DIMENSION_ID));

    private final CompetitionEventService events =
            new CompetitionEventService(Path.of("config", "forge-competition.properties"));
    private final Map<UUID, PendingAdmission> pending = new ConcurrentHashMap<>();
    private CompetitionBuildingMatch buildingMatch;

    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                registerCommands(dispatcher));
        ServerTickEvents.END_SERVER_TICK.register(this::tick);
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) ->
                onJoin(handler.getPlayer(), server));
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            PendingAdmission admission = pending.remove(handler.getPlayer().getUUID());
            if (admission != null) removeTemporaryChest(admission);
        });
        ServerLifecycleEvents.SERVER_STARTED.register(this::recoverBuildingRound);
    }

    private void registerCommands(com.mojang.brigadier.CommandDispatcher<net.minecraft.commands.CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("competition")
                .then(Commands.literal("build")
                        .then(Commands.literal("start")
                                .then(Commands.argument("players", StringArgumentType.greedyString())
                                        .requires(source -> source.isPlayer()
                                                && ForgeSoloFabric.isAdmin((ServerPlayer) source.getEntity()))
                                        .executes(ctx -> startBuildingRound(ctx.getSource().getPlayerOrException(),
                                                StringArgumentType.getString(ctx, "players")))))
                        .then(Commands.literal("finish")
                                .requires(source -> source.isPlayer()
                                        && ForgeSoloFabric.isAdmin((ServerPlayer) source.getEntity()))
                                .executes(ctx -> finishBuildingRound(ctx.getSource().getPlayerOrException()))))
                .then(Commands.literal("start")
                        .requires(source -> source.isPlayer() && ForgeSoloFabric.isAdmin((ServerPlayer) source.getEntity()))
                        .executes(ctx -> startSubworld(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("menu")
                        .requires(source -> source.isPlayer() && ForgeSoloFabric.isAdmin((ServerPlayer) source.getEntity()))
                        .executes(ctx -> showOperatorMenu(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("join")
                        .executes(ctx -> requestAdmission(ctx.getSource().getPlayerOrException(), false)))
                .then(Commands.literal("end")
                        .requires(source -> source.isPlayer()
                                && ForgeSoloFabric.isAdmin((ServerPlayer) source.getEntity()))
                        .executes(ctx -> endEvent(ctx.getSource().getPlayerOrException()))));

        // Attach the requested force-entry shortcut to vanilla's existing /tp command.
        var tp = dispatcher.getRoot().getChild("tp");
        if (tp != null) {
            tp.addChild(Commands.literal("competition")
                    .executes(ctx -> requestAdmission(ctx.getSource().getPlayerOrException(), true)).build());
        }
    }

    private int showOperatorMenu(ServerPlayer operator) {
        if (!ForgeSoloFabric.isAdmin(operator)) return 0;
        boolean sent = BedrockFormService.showButtons(operator, "FORGE SOLO • COMPETITION",
                "Operator controls. All actions are validated on the server.",
                List.of("START SUBWORLD", "END COMPETITION", "EVENT STATUS"), index -> {
                    switch (index) {
                        case 0 -> startSubworld(operator);
                        case 1 -> endEvent(operator);
                        case 2 -> operator.sendSystemMessage(Component.literal(events.isOpen()
                                ? "§aCompetition is OPEN: " + events.eventType().orElse(null)
                                + " • Participants: " + events.members().size()
                                : "§7Competition is CLOSED."));
                        default -> { }
                    }
                });
        if (!sent) operator.sendSystemMessage(Component.literal("§eOperator menu is available to Bedrock players. Use /competition start, /competition build start <players>, or /competition end from Java."));
        return 1;
    }

    private int startSubworld(ServerPlayer operator) {
        if (events.isOpen()) {
            operator.sendSystemMessage(Component.literal("§cA competition event is already open."));
            return 0;
        }
        events.open(CompetitionEventService.EventType.BUILDING);
        MinecraftServer server = operator.level().getServer();
        announceCompetitionStart(server);
        if (server != null) {
            for (ServerPlayer online : server.getPlayerList().getPlayers()) {
                beginAdmission(online, CompetitionEventService.MemberState.SPECTATOR, false);
            }
        }
        operator.sendSystemMessage(Component.literal("§aCompetition subworld is open. Players can use /competition join. Start a building round with /competition build start <players>."));
        return 1;
    }

    private void announceCompetitionStart(MinecraftServer server) {
        if (server == null) return;
        for (ServerPlayer online : server.getPlayerList().getPlayers()) {
            online.connection.send(new ClientboundSetTitlesAnimationPacket(10, 70, 20));
            online.connection.send(new ClientboundSetTitleTextPacket(Component.literal("§6§lCOMPETITION SUBWORLD")));
            online.connection.send(new ClientboundSetSubtitleTextPacket(Component.literal("§fThe event is open • Prepare your inventory before joining")));
            online.sendSystemMessage(Component.literal("§eCompetition is now open. Use /competition join when ready."));
        }
    }

    private int startBuildingRound(ServerPlayer operator, String names) {
        MinecraftServer server = operator.level().getServer();
        if (server == null) return 0;
        if (events.isOpen() && events.eventType().orElse(null) != CompetitionEventService.EventType.BUILDING) {
            operator.sendSystemMessage(Component.literal("§cA different competition event is already open."));
            return 0;
        }
        if (buildingMatch != null && !buildingMatch.isFinished()) {
            operator.sendSystemMessage(Component.literal("§cThe current building round is still active."));
            return 0;
        }

        Set<UUID> builders = new LinkedHashSet<>();
        List<ServerPlayer> selected = new ArrayList<>();
        for (String name : names.trim().split("[,\\s]+")) {
            if (name.isBlank()) continue;
            ServerPlayer player = server.getPlayerList().getPlayerByName(name);
            if (player == null) {
                operator.sendSystemMessage(Component.literal("§cPlayer is not online: " + name));
                return 0;
            }
            if (!builders.add(player.getUUID())) {
                operator.sendSystemMessage(Component.literal("§cDuplicate builder: " + name));
                return 0;
            }
            selected.add(player);
        }
        if (builders.isEmpty()) {
            operator.sendSystemMessage(Component.literal("§cSelect at least one online builder."));
            return 0;
        }

        if (!events.isOpen()) {
            events.open(CompetitionEventService.EventType.BUILDING);
            announceCompetitionStart(server);
            for (ServerPlayer online : server.getPlayerList().getPlayers()) {
                beginAdmission(online, CompetitionEventService.MemberState.SPECTATOR, false);
            }
        }
        buildingMatch = CompetitionBuildingMatch.start(builders, System.currentTimeMillis());
        events.setBracketSnapshot(encodeBuildingRound(builders, buildingMatch.endsAt()));

        for (ServerPlayer player : selected) {
            var existing = events.member(player.getUUID());
            if (existing.isPresent()) {
                events.setState(player.getUUID(), CompetitionEventService.MemberState.BUILDER);
                moveIntoCompetition(player, server, GameType.CREATIVE);
            } else {
                beginAdmission(player, CompetitionEventService.MemberState.BUILDER, false);
            }
        }

        operator.sendSystemMessage(Component.literal("§aBuilding round started. Builders have 10 minutes; everyone else is a spectator."));
        return selected.size();
    }

    private int finishBuildingRound(ServerPlayer operator) {
        if (buildingMatch == null || !buildingMatch.finishEarly()) {
            operator.sendSystemMessage(Component.literal("§cThere is no active building round."));
            return 0;
        }
        finishBuilderModes();
        events.setBracketSnapshot("");
        operator.sendSystemMessage(Component.literal("§eBuilding round finished. Builders are now spectators; the event remains open."));
        return 1;
    }

    private int requestAdmission(ServerPlayer player, boolean force) {
        if (!events.isOpen()) {
            player.sendSystemMessage(Component.literal("§cNo competition event is currently open."));
            return 0;
        }
        var existing = events.member(player.getUUID());
        if (existing.isPresent()) {
            MinecraftServer server = player.level().getServer();
            if (server != null) {
                GameType mode = modeFor(existing.get().state());
                moveIntoCompetition(player, server, mode);
                return 1;
            }
        }
        beginAdmission(player, CompetitionEventService.MemberState.SPECTATOR, force);
        return 1;
    }

    private void beginAdmission(ServerPlayer player, CompetitionEventService.MemberState state, boolean force) {
        PendingAdmission previous = pending.remove(player.getUUID());
        if (previous != null) removeTemporaryChest(previous);

        BlockPos chestPos = null;
        ServerLevel chestLevel = player.level();
        if (!force && !TestDimensionProtection.isCompetitionDimension(player.level())) {
            BlockPos candidate = player.blockPosition().relative(player.getDirection());
            if (!chestLevel.getBlockState(candidate).isAir()) candidate = candidate.above();
            if (chestLevel.getBlockState(candidate).isAir()) {
                chestLevel.setBlock(candidate, Blocks.ENDER_CHEST.defaultBlockState(), 3);
                chestPos = candidate;
            }
        }

        pending.put(player.getUUID(), new PendingAdmission(state, force, chestLevel, chestPos));
        if (force) {
            player.sendSystemMessage(Component.literal("§eForce entry requested. Your current inventory will be preserved for return."));
        } else if (player.getInventory().isEmpty()) {
            player.sendSystemMessage(Component.literal("§7Preparing competition entry..."));
        } else {
            player.sendSystemMessage(Component.literal("§eStore your inventory in the Ender Chest in front of you. Entry begins when your inventory is empty. Use §f/tp competition§e to force entry."));
        }
    }

    private void tick(MinecraftServer server) {
        pendingServer = server;
        for (Map.Entry<UUID, PendingAdmission> entry : List.copyOf(pending.entrySet())) {
            ServerPlayer player = server.getPlayerList().getPlayer(entry.getKey());
            if (player == null) continue;
            PendingAdmission admission = entry.getValue();
            if (admission.force() || player.getInventory().isEmpty()) {
                if (pending.remove(entry.getKey(), admission)) {
                    removeTemporaryChest(admission);
                    admitAndTeleport(player, server, admission.state());
                }
            }
        }

        if (buildingMatch != null && buildingMatch.tick(System.currentTimeMillis())) {
            finishBuilderModes();
            events.setBracketSnapshot("");
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                if (TestDimensionProtection.isCompetitionDimension(player.level())) {
                    player.sendSystemMessage(Component.literal("§eThe building round has ended. You are now a spectator."));
                }
            }
        }

        ServerLevel competition = server.getLevel(DIMENSION_KEY);
        if (competition != null) {
            for (ServerPlayer player : competition.players()) {
                var member = events.member(player.getUUID());
                if (member.isEmpty() || member.get().state() != CompetitionEventService.MemberState.BUILDER
                        || buildingMatch == null || buildingMatch.isFinished()
                        || !buildingMatch.builders().contains(player.getUUID())) {
                    player.setGameMode(GameType.SPECTATOR);
                } else {
                    player.setGameMode(GameType.CREATIVE);
                }
            }
        }
    }

    private void admitAndTeleport(ServerPlayer player, MinecraftServer server,
                                  CompetitionEventService.MemberState state) {
        String snapshot = CompetitionPlayerState.capture(player);
        // Persist the complete pre-event state first. This is the recovery
        // escrow for forced entry; normal entry has already moved items into
        // the player's private Ender Chest before this snapshot is captured.
        events.admit(player.getUUID(), snapshot, state);
        moveIntoCompetition(player, server, modeFor(state));
    }

    private void moveIntoCompetition(ServerPlayer player, MinecraftServer server, GameType mode) {
        ServerLevel destination = server.getLevel(DIMENSION_KEY);
        if (destination == null) {
            player.sendSystemMessage(Component.literal("§cCompetition dimension is unavailable."));
            return;
        }
        player.closeContainer();
        // The persistent return snapshot is written before admission. Never let
        // competition gear survive a reconnect or a second teleport into the event.
        player.getInventory().clearContent();
        if (player.level() != destination) {
            player.teleportTo(destination, 0.5, 80.0, 0.5, Set.of(), 0.0f, 0.0f, true);
        }
        player.setGameMode(mode);
    }

    private void finishBuilderModes() {
        for (Map.Entry<UUID, CompetitionEventService.MemberView> entry : events.members().entrySet()) {
            if (entry.getValue().state() == CompetitionEventService.MemberState.BUILDER) {
                events.setState(entry.getKey(), CompetitionEventService.MemberState.SPECTATOR);
                ServerPlayer player = findOnline(entry.getKey());
                if (player != null) player.setGameMode(GameType.SPECTATOR);
            }
        }
    }

    private int endEvent(ServerPlayer operator) {
        if (!events.isOpen() && events.members().isEmpty()) {
            operator.sendSystemMessage(Component.literal("§cNo competition event is open."));
            return 0;
        }
        Map<UUID, CompetitionEventService.MemberView> restore = events.closeForRestoration();
        buildingMatch = null;
        events.setBracketSnapshot("");
        pending.values().forEach(CompetitionDimensionEntrypoint::removeTemporaryChest);
        pending.clear();

        int restored = 0;
        for (UUID id : restore.keySet()) {
            ServerPlayer player = findOnline(id);
            if (player != null && restorePlayer(player, operator.level().getServer(), restore.get(id).snapshot())) {
                restored++;
            }
        }
        operator.sendSystemMessage(Component.literal("§aCompetition closed. Restored " + restored
                + " online players; offline players will be restored when they rejoin."));
        return 1;
    }

    private void onJoin(ServerPlayer player, MinecraftServer server) {
        pendingServer = server;
        var member = events.member(player.getUUID());
        if (member.isEmpty()) {
            if (events.isOpen()) {
                announceLateJoin(player);
                CompetitionEventService.MemberState state = buildingMatch != null && !buildingMatch.isFinished()
                        && buildingMatch.builders().contains(player.getUUID())
                        ? CompetitionEventService.MemberState.BUILDER
                        : CompetitionEventService.MemberState.SPECTATOR;
                beginAdmission(player, state, false);
            }
            return;
        }
        if (!events.isOpen()) {
            restorePlayer(player, server, member.get().snapshot());
            return;
        }
        if (events.eventType().orElse(null) == CompetitionEventService.EventType.BUILDING
                && buildingMatch != null && !buildingMatch.isFinished()
                && buildingMatch.builders().contains(player.getUUID())
                && member.get().state() == CompetitionEventService.MemberState.BUILDER) {
            moveIntoCompetition(player, server, GameType.CREATIVE);
        } else {
            moveIntoCompetition(player, server, modeFor(member.get().state()));
        }
    }

    private void announceLateJoin(ServerPlayer player) {
        player.connection.send(new ClientboundSetTitlesAnimationPacket(10, 70, 20));
        player.connection.send(new ClientboundSetTitleTextPacket(Component.literal("§6§lCOMPETITION SUBWORLD")));
        player.connection.send(new ClientboundSetSubtitleTextPacket(Component.literal("§fThe event is active • Prepare your inventory before joining")));
        player.sendSystemMessage(Component.literal("§eCompetition is active. Use /competition join when ready."));
    }

    private void recoverBuildingRound(MinecraftServer server) {
        pendingServer = server;
        if (!events.isOpen() || events.eventType().orElse(null) != CompetitionEventService.EventType.BUILDING) return;
        String saved = events.bracketSnapshot().orElse("");
        if (saved.isBlank()) return;
        String[] parts = saved.split("\\|", 3);
        if (parts.length != 3 || !parts[0].equals("BUILD")) return;
        try {
            long endsAt = Long.parseLong(parts[1]);
            Set<UUID> builders = new LinkedHashSet<>();
            for (String value : parts[2].split(",")) if (!value.isBlank()) builders.add(UUID.fromString(value));
            if (!builders.isEmpty()) {
                buildingMatch = CompetitionBuildingMatch.restore(builders, endsAt);
                if (buildingMatch.tick(System.currentTimeMillis())) {
                    finishBuilderModes();
                    events.setBracketSnapshot("");
                }
            }
        } catch (RuntimeException exception) {
            ForgeSoloFabric.LOGGER.error("Unable to recover building competition round.", exception);
        }
    }

    private boolean restorePlayer(ServerPlayer player, MinecraftServer server, String snapshot) {
        if (server == null) return false;
        try {
            if (!CompetitionPlayerState.restore(player, server, snapshot)) return false;
            events.acknowledgeRestored(player.getUUID());
            return true;
        } catch (RuntimeException exception) {
            ForgeSoloFabric.LOGGER.error("Unable to restore competition state for {}.", player.getGameProfile().name(), exception);
            return false;
        }
    }

    private ServerPlayer findOnline(UUID id) {
        MinecraftServer server = pendingServer;
        return server == null ? null : server.getPlayerList().getPlayer(id);
    }

    private MinecraftServer pendingServer;

    private static GameType modeFor(CompetitionEventService.MemberState state) {
        return state == CompetitionEventService.MemberState.BUILDER ? GameType.CREATIVE : GameType.SPECTATOR;
    }

    private static String encodeBuildingRound(Set<UUID> builders, long endsAt) {
        return "BUILD|" + endsAt + "|" + builders.stream().map(UUID::toString)
                .collect(java.util.stream.Collectors.joining(","));
    }

    private static void removeTemporaryChest(PendingAdmission admission) {
        if (admission.chestPos() != null
                && admission.chestLevel().getBlockState(admission.chestPos()).is(Blocks.ENDER_CHEST)) {
            admission.chestLevel().removeBlock(admission.chestPos(), false);
        }
    }

    private record PendingAdmission(CompetitionEventService.MemberState state, boolean force,
                                    ServerLevel chestLevel, BlockPos chestPos) { }
}
