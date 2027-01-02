package com.forgemagic.fabric;

import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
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
    private final Set<UUID> readyAdmissions = ConcurrentHashMap.newKeySet();
    private CompetitionBuildingMatch buildingMatch;
    private CompetitionMatchQueue pvpQueue;

    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                registerCommands(dispatcher));
        ServerTickEvents.END_SERVER_TICK.register(this::tick);
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, damageSource) -> {
            if (entity instanceof ServerPlayer player) handlePvpDeath(player);
        });
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) ->
                onJoin(handler.getPlayer(), server));
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            PendingAdmission admission = pending.remove(handler.getPlayer().getUUID());
            if (admission != null) removeTemporaryChest(admission);
            readyAdmissions.remove(handler.getPlayer().getUUID());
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
                .then(Commands.literal("pvp")
                        .then(Commands.literal("start")
                                .then(Commands.argument("players", StringArgumentType.greedyString())
                                        .requires(source -> source.isPlayer() && ForgeSoloFabric.isAdmin((ServerPlayer) source.getEntity()))
                                        .executes(ctx -> startPvpTournament(ctx.getSource().getPlayerOrException(), StringArgumentType.getString(ctx, "players")))))
                        .then(Commands.literal("fight")
                                .requires(source -> source.isPlayer() && ForgeSoloFabric.isAdmin((ServerPlayer) source.getEntity()))
                                .executes(ctx -> startPvpFight(ctx.getSource().getPlayerOrException())))
                        .then(Commands.literal("winner")
                                .then(Commands.argument("player", StringArgumentType.word())
                                        .requires(source -> source.isPlayer() && ForgeSoloFabric.isAdmin((ServerPlayer) source.getEntity()))
                                        .executes(ctx -> recordPvpWinner(ctx.getSource().getPlayerOrException(), StringArgumentType.getString(ctx, "player")))))
                        .then(Commands.literal("status")
                                .requires(source -> source.isPlayer() && ForgeSoloFabric.isAdmin((ServerPlayer) source.getEntity()))
                                .executes(ctx -> showPvpStatus(ctx.getSource().getPlayerOrException()))))
                .then(Commands.literal("menu")
                        .requires(source -> source.isPlayer() && ForgeSoloFabric.isAdmin((ServerPlayer) source.getEntity()))
                        .executes(ctx -> showOperatorMenu(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("join")
                        .executes(ctx -> requestAdmission(ctx.getSource().getPlayerOrException(), false)))
                .then(Commands.literal("ready")
                        .executes(ctx -> confirmAdmission(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("leave")
                        .executes(ctx -> leaveCompetition(ctx.getSource().getPlayerOrException())))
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
                List.of("START SUBWORLD", "END COMPETITION", "EVENT STATUS", "START PVP FIGHT", "PVP STATUS"), index -> {
                    switch (index) {
                        case 0 -> startSubworld(operator);
                        case 1 -> endEvent(operator);
                        case 2 -> operator.sendSystemMessage(Component.literal(events.isOpen()
                                ? "§aCompetition is OPEN: " + events.eventType().orElse(null)
                                + " • Participants: " + events.members().size()
                                : "§7Competition is CLOSED."));
                        case 3 -> startPvpFight(operator);
                        case 4 -> showPvpStatus(operator);
                        default -> { }
                    }
                });
        if (!sent) operator.sendSystemMessage(Component.literal("§eOperator menu is available to Bedrock players. Use /competition start, /competition build start <players>, /competition pvp start <players>, or /competition end from Java."));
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

    private int leaveCompetition(ServerPlayer player) {
        UUID id = player.getUUID();
        PendingAdmission admission = pending.remove(id);
        if (admission != null) {
            removeTemporaryChest(admission);
            readyAdmissions.remove(id);
            player.sendSystemMessage(Component.literal("§eCompetition entry cancelled."));
            return 1;
        }

        var member = events.member(id);
        if (member.isEmpty()) {
            player.sendSystemMessage(Component.literal("§cYou are not registered in the competition."));
            return 0;
        }

        MinecraftServer server = player.level().getServer();
        if (server == null || !restorePlayer(player, server, member.get().snapshot())) {
            player.sendSystemMessage(Component.literal("§cCould not safely restore your player state. Your recovery snapshot was kept; contact an operator."));
            return 0;
        }

        player.sendSystemMessage(Component.literal("§aYou have left the competition. The event continues for everyone else."));
        return 1;
    }

    private int confirmAdmission(ServerPlayer player) {
        if (!pending.containsKey(player.getUUID())) {
            player.sendSystemMessage(Component.literal("§cNo pending competition entry. Use /competition join first."));
            return 0;
        }
        readyAdmissions.add(player.getUUID());
        player.sendSystemMessage(Component.literal("§aPreparation confirmed. Your remaining inventory and equipment are being secured before teleport."));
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
        readyAdmissions.remove(player.getUUID());
        if (force) {
            player.sendSystemMessage(Component.literal("§eForce entry requested. Your current inventory will be preserved for return."));
        } else {
            player.sendSystemMessage(Component.literal("§eStore items in the Ender Chest in front of you, then use §f/competition ready§e. Any items left in your inventory and armor will also be saved in private server escrow, so the 27-slot chest limit cannot block entry."));
        }
    }

    private void tick(MinecraftServer server) {
        pendingServer = server;
        for (Map.Entry<UUID, PendingAdmission> entry : List.copyOf(pending.entrySet())) {
            ServerPlayer player = server.getPlayerList().getPlayer(entry.getKey());
            if (player == null) continue;
            PendingAdmission admission = entry.getValue();
            if (admission.force() || readyAdmissions.remove(entry.getKey())) {
                if (pending.remove(entry.getKey(), admission)) {
                    removeTemporaryChest(admission);
                    admitAndTeleport(player, server, admission.state());
                }
            }
        }

        if (pvpQueue != null) {
            var started = pvpQueue.tick(System.currentTimeMillis());
            started.ifPresent(match -> setPvpFightersMode(match, server, GameType.SURVIVAL));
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
                if (member.isEmpty()) {
                    player.setGameMode(GameType.SPECTATOR);
                } else if (member.get().state() == CompetitionEventService.MemberState.BUILDER
                        && buildingMatch != null && !buildingMatch.isFinished()
                        && buildingMatch.builders().contains(player.getUUID())) {
                    player.setGameMode(GameType.CREATIVE);
                } else if (member.get().state() == CompetitionEventService.MemberState.PVP_ACTIVE
                        && pvpQueue != null && pvpQueue.phase() == CompetitionMatchQueue.Phase.FIGHTING
                        && isActivePvpFighter(player.getUUID())) {
                    player.setGameMode(GameType.SURVIVAL);
                } else if (member.get().state() == CompetitionEventService.MemberState.PVP_ACTIVE
                        || member.get().state() == CompetitionEventService.MemberState.PVP_ADVANCED) {
                    player.setGameMode(GameType.CREATIVE);
                } else {
                    player.setGameMode(GameType.SPECTATOR);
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
        pvpQueue = null;
        events.setBracketSnapshot("");
        pending.values().forEach(CompetitionDimensionEntrypoint::removeTemporaryChest);
        pending.clear();
        readyAdmissions.clear();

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


    private int startPvpTournament(ServerPlayer operator, String names) {
        MinecraftServer server = operator.level().getServer();
        if (server == null) return 0;
        if (events.isOpen() && events.eventType().orElse(null) != CompetitionEventService.EventType.PVP) {
            operator.sendSystemMessage(Component.literal("§cA building event is already open. End it before starting PvP."));
            return 0;
        }
        if (pvpQueue != null && pvpQueue.phase() != CompetitionMatchQueue.Phase.COMPLETE) {
            operator.sendSystemMessage(Component.literal("§cA PvP tournament is already active."));
            return 0;
        }
        List<UUID> entrants = new ArrayList<>();
        List<ServerPlayer> selected = new ArrayList<>();
        for (String name : names.trim().split("[,\\s]+")) {
            if (name.isBlank()) continue;
            ServerPlayer player = server.getPlayerList().getPlayerByName(name);
            if (player == null) {
                operator.sendSystemMessage(Component.literal("§cPlayer is not online: " + name));
                return 0;
            }
            if (entrants.contains(player.getUUID())) {
                operator.sendSystemMessage(Component.literal("§cDuplicate entrant: " + name));
                return 0;
            }
            entrants.add(player.getUUID());
            selected.add(player);
        }
        if (!(entrants.size() == 2 || entrants.size() == 4 || entrants.size() == 6
                || entrants.size() == 8 || entrants.size() == 10)) {
            operator.sendSystemMessage(Component.literal("§cPvP tournament requires exactly 2, 4, 6, 8, or 10 online players."));
            return 0;
        }
        if (!events.isOpen()) {
            events.open(CompetitionEventService.EventType.PVP);
            announceCompetitionStart(server);
            for (ServerPlayer online : server.getPlayerList().getPlayers()) {
                beginAdmission(online, CompetitionEventService.MemberState.SPECTATOR, false);
            }
        }
        // A completed bracket can be replaced without closing the competition event.
        // Reset previous entrants so only this bracket controls their roles.
        for (UUID previousEntrant : events.members().keySet()) {
            events.setState(previousEntrant, CompetitionEventService.MemberState.SPECTATOR);
            ServerPlayer previousPlayer = server.getPlayerList().getPlayer(previousEntrant);
            if (previousPlayer != null) previousPlayer.setGameMode(GameType.SPECTATOR);
        }
        try {
            pvpQueue = new CompetitionMatchQueue(CompetitionBracket.create(entrants));
        } catch (RuntimeException exception) {
            operator.sendSystemMessage(Component.literal("§cCould not create bracket: " + exception.getMessage()));
            return 0;
        }
        var next = pvpQueue.prepareNext(System.currentTimeMillis());
        if (next.isEmpty()) {
            operator.sendSystemMessage(Component.literal("§cThe bracket has no playable match."));
            return 0;
        }
        setPvpFighters(next.get(), server, true);
        for (ServerPlayer player : selected) {
            if (!isActivePvpFighter(player.getUUID())) {
                var member = events.member(player.getUUID());
                if (member.isPresent()) events.setState(player.getUUID(), CompetitionEventService.MemberState.PVP_QUEUED);
                else beginAdmission(player, CompetitionEventService.MemberState.PVP_QUEUED, false);
            }
        }
        events.setBracketSnapshot(encodePvpSnapshot());
        announcePvpMatch(server, next.get(), "PREPARATION — 10 MINUTES");
        operator.sendSystemMessage(Component.literal("§aPvP bracket created for " + entrants.size()
                + " players. One match at a time; use /competition pvp fight to start early."));
        return entrants.size();
    }

    private void prepareNextPvpMatch(ServerPlayer operator) {
        if (pvpQueue == null) return;
        var next = pvpQueue.prepareNext(System.currentTimeMillis());
        if (next.isEmpty()) {
            UUID champion = pvpQueue.champion().orElse(null);
            if (champion != null) {
                ServerPlayer winner = findOnline(champion);
                if (winner != null) winner.sendSystemMessage(Component.literal("§6§lTOURNAMENT CHAMPION!"));
                if (operator != null) operator.sendSystemMessage(Component.literal("§6Tournament complete. Champion: " + (winner == null ? champion : winner.getGameProfile().name())));
            }
            events.setBracketSnapshot(encodePvpSnapshot());
            return;
        }
        MinecraftServer server = pendingServer;
        if (server != null) {
            setPvpFighters(next.get(), server, false);
            announcePvpMatch(server, next.get(), "PREPARATION — 10 MINUTES");
        }
        events.setBracketSnapshot(encodePvpSnapshot());
    }

    private void setPvpFighters(CompetitionMatchQueue.MatchState match, MinecraftServer server, boolean initial) {
        setPvpPlayer(match.playerA(), server, CompetitionEventService.MemberState.PVP_ACTIVE);
        setPvpPlayer(match.playerB(), server, CompetitionEventService.MemberState.PVP_ACTIVE);
        ServerPlayer a = server.getPlayerList().getPlayer(match.playerA());
        ServerPlayer b = server.getPlayerList().getPlayer(match.playerB());
        if (a != null) moveIntoCompetition(a, server, GameType.CREATIVE);
        if (b != null) moveIntoCompetition(b, server, GameType.CREATIVE);
    }

    private void setPvpFightersMode(CompetitionMatchQueue.MatchState match, MinecraftServer server, GameType mode) {
        ServerPlayer a = server.getPlayerList().getPlayer(match.playerA());
        ServerPlayer b = server.getPlayerList().getPlayer(match.playerB());
        if (a != null) a.setGameMode(mode);
        if (b != null) b.setGameMode(mode);
        announcePvpMatch(server, match, "FIGHT — ONE LIFE");
    }

    private void setPvpPlayer(UUID id, MinecraftServer server, CompetitionEventService.MemberState state) {
        var member = events.member(id);
        if (member.isPresent()) {
            events.setState(id, state);
            ServerPlayer player = server.getPlayerList().getPlayer(id);
            if (player != null) moveIntoCompetition(player, server, GameType.CREATIVE);
        } else {
            ServerPlayer player = server.getPlayerList().getPlayer(id);
            if (player != null) beginAdmission(player, state, false);
        }
    }

    private boolean isPvpEntrant(UUID id) {
        if (pvpQueue == null) return false;
        return pvpQueue.bracket().rounds().stream().flatMap(round -> round.matches().stream())
                .anyMatch(match -> id.equals(match.playerA()) || id.equals(match.playerB()));
    }

    private boolean isActivePvpFighter(UUID id) {
        if (pvpQueue == null) return false;
        var active = pvpQueue.activeMatch();
        return active.isPresent() && (id.equals(active.get().playerA()) || id.equals(active.get().playerB()));
    }

    private void announcePvpMatch(MinecraftServer server, CompetitionMatchQueue.MatchState match, String subtitle) {
        ServerPlayer a = server.getPlayerList().getPlayer(match.playerA());
        ServerPlayer b = server.getPlayerList().getPlayer(match.playerB());
        String an = a == null ? match.playerA().toString() : a.getGameProfile().name();
        String bn = b == null ? match.playerB().toString() : b.getGameProfile().name();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            player.sendSystemMessage(Component.literal("§6PvP Round " + match.round() + ": §f" + an + " §7vs §f" + bn + " §8• " + subtitle));
        }
    }

    private int startPvpFight(ServerPlayer operator) {
        if (pvpQueue == null) {
            operator.sendSystemMessage(Component.literal("§cNo PvP tournament is active."));
            return 0;
        }
        try {
            var match = pvpQueue.startImmediately();
            MinecraftServer server = operator.level().getServer();
            if (server != null) setPvpFightersMode(match, server, GameType.SURVIVAL);
            events.setBracketSnapshot(encodePvpSnapshot());
            return 1;
        } catch (RuntimeException exception) {
            operator.sendSystemMessage(Component.literal("§cCannot start fight: " + exception.getMessage()));
            return 0;
        }
    }

    private int recordPvpWinner(ServerPlayer operator, String playerName) {
        if (pvpQueue == null) {
            operator.sendSystemMessage(Component.literal("§cNo PvP tournament is active."));
            return 0;
        }
        ServerPlayer winner = operator.level().getServer().getPlayerList().getPlayerByName(playerName);
        if (winner == null) {
            operator.sendSystemMessage(Component.literal("§cWinner must be online: " + playerName));
            return 0;
        }
        try {
            CompetitionMatchQueue.Result result = pvpQueue.finish(winner.getUUID());
            events.setState(result.loser(), CompetitionEventService.MemberState.SPECTATOR);
            events.setState(result.winner(), CompetitionEventService.MemberState.PVP_ADVANCED);
            ServerPlayer loser = findOnline(result.loser());
            if (loser != null) loser.setGameMode(GameType.SPECTATOR);
            winner.setGameMode(GameType.CREATIVE);
            winner.sendSystemMessage(Component.literal("§aYou won. You advance to the next round."));
            if (loser != null) loser.sendSystemMessage(Component.literal("§cYou lost this match and are now a spectator."));
            events.setBracketSnapshot(encodePvpSnapshot());
            if (result.tournamentComplete()) {
                operator.sendSystemMessage(Component.literal("§6Tournament champion: " + winner.getGameProfile().name()));
            } else {
                prepareNextPvpMatch(operator);
            }
            return 1;
        } catch (RuntimeException exception) {
            operator.sendSystemMessage(Component.literal("§cCould not record winner: " + exception.getMessage()));
            return 0;
        }
    }


    private void handlePvpDeath(ServerPlayer loser) {
        if (pvpQueue == null || pvpQueue.phase() != CompetitionMatchQueue.Phase.FIGHTING
                || !isActivePvpFighter(loser.getUUID())) return;
        var match = pvpQueue.activeMatch().orElse(null);
        if (match == null) return;
        UUID winnerId = loser.getUUID().equals(match.playerA()) ? match.playerB() : match.playerA();
        try {
            CompetitionMatchQueue.Result result = pvpQueue.finish(winnerId);
            events.setState(result.loser(), CompetitionEventService.MemberState.SPECTATOR);
            events.setState(result.winner(), CompetitionEventService.MemberState.PVP_ADVANCED);
            loser.setGameMode(GameType.SPECTATOR);
            ServerPlayer winner = findOnline(winnerId);
            if (winner != null) {
                winner.setGameMode(GameType.CREATIVE);
                winner.sendSystemMessage(Component.literal("§aYour opponent was eliminated. You advance to the next round."));
            }
            loser.sendSystemMessage(Component.literal("§cYou have been eliminated. You are now a spectator."));
            events.setBracketSnapshot(encodePvpSnapshot());
            if (!result.tournamentComplete()) prepareNextPvpMatch(null);
            else if (winner != null) winner.sendSystemMessage(Component.literal("§6§lTOURNAMENT CHAMPION!"));
        } catch (RuntimeException exception) {
            ForgeSoloFabric.LOGGER.error("Unable to resolve PvP elimination for {}.", loser.getGameProfile().name(), exception);
        }
    }

    private int showPvpStatus(ServerPlayer operator) {
        if (pvpQueue == null) {
            operator.sendSystemMessage(Component.literal("§7No active PvP bracket."));
            return 0;
        }
        var active = pvpQueue.activeMatch();
        operator.sendSystemMessage(Component.literal("§ePvP phase: " + pvpQueue.phase()
                + " • Completed fights: " + pvpQueue.bracket().completedFightCount()
                + " • Active match: " + active.map(m -> m.matchId() + " / round " + m.round()).orElse("none")
                + " • Champion: " + pvpQueue.champion().map(UUID::toString).orElse("pending")));
        return 1;
    }

    private String encodePvpSnapshot() {
        if (pvpQueue == null) return "";
        StringBuilder value = new StringBuilder("PVP|");
        for (CompetitionBracket.RoundView round : pvpQueue.bracket().rounds()) {
            for (CompetitionBracket.MatchView match : round.matches()) {
                value.append(round.number()).append(',').append(match.id()).append(',')
                        .append(match.playerA()).append(',')
                        .append(match.playerB() == null ? "-" : match.playerB()).append(',')
                        .append(match.winner() == null ? "-" : match.winner()).append(';');
            }
        }
        value.append("|champion=").append(pvpQueue.champion().map(UUID::toString).orElse("-"));
        value.append("|phase=").append(pvpQueue.phase());
        return value.toString();
    }

    private void onJoin(ServerPlayer player, MinecraftServer server) {
        pendingServer = server;
        var member = events.member(player.getUUID());
        if (member.isEmpty()) {
            if (events.isOpen()) {
                announceLateJoin(player);
                CompetitionEventService.MemberState state;
                if (buildingMatch != null && !buildingMatch.isFinished()
                        && buildingMatch.builders().contains(player.getUUID())) {
                    state = CompetitionEventService.MemberState.BUILDER;
                } else if (pvpQueue != null && isPvpEntrant(player.getUUID())) {
                    state = isActivePvpFighter(player.getUUID())
                            ? CompetitionEventService.MemberState.PVP_ACTIVE
                            : CompetitionEventService.MemberState.PVP_QUEUED;
                } else {
                    state = CompetitionEventService.MemberState.SPECTATOR;
                }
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
        if (!events.isOpen()) return;
        String saved = events.bracketSnapshot().orElse("");
        if (events.eventType().orElse(null) == CompetitionEventService.EventType.PVP
                && saved.startsWith("PVP|")) {
            try {
                String[] sections = saved.split("\\|", 4);
                if (sections.length < 2) throw new IllegalArgumentException("Incomplete PvP snapshot.");
                Map<Integer, List<CompetitionBracket.MatchView>> rounds = new java.util.TreeMap<>();
                Set<UUID> entrants = new LinkedHashSet<>();
                for (String record : sections[1].split(";")) {
                    if (record.isBlank()) continue;
                    String[] fields = record.split(",", -1);
                    if (fields.length != 5) throw new IllegalArgumentException("Invalid PvP match record.");
                    int round = Integer.parseInt(fields[0]);
                    UUID a = UUID.fromString(fields[2]);
                    UUID b = fields[3].equals("-") ? null : UUID.fromString(fields[3]);
                    UUID winner = fields[4].equals("-") ? null : UUID.fromString(fields[4]);
                    if (round == 1) {
                        entrants.add(a);
                        if (b != null) entrants.add(b);
                    }
                    rounds.computeIfAbsent(round, ignored -> new ArrayList<>())
                            .add(new CompetitionBracket.MatchView(fields[1], round, a, b, winner));
                }
                List<CompetitionBracket.RoundView> savedRounds = rounds.entrySet().stream()
                        .map(entry -> new CompetitionBracket.RoundView(entry.getKey(), List.copyOf(entry.getValue())))
                        .toList();
                UUID champion = null;
                for (String section : sections) {
                    if (section.startsWith("champion=") && !section.substring(9).equals("-")) {
                        champion = UUID.fromString(section.substring(9));
                    }
                }
                CompetitionBracket bracket = CompetitionBracket.restore(
                        new CompetitionBracket.Snapshot(entrants.size(), savedRounds, champion));
                pvpQueue = new CompetitionMatchQueue(bracket);
                if (!bracket.isComplete()) {
                    var match = pvpQueue.prepareNext(System.currentTimeMillis());
                    if (match.isPresent()) {
                        setPvpFighters(match.get(), server, false);
                        boolean wasFighting = java.util.Arrays.stream(sections).anyMatch(section -> section.equals("phase=FIGHTING"));
                        if (wasFighting) {
                            var fighting = pvpQueue.startImmediately();
                            setPvpFightersMode(fighting, server, GameType.SURVIVAL);
                        }
                    }
                    for (Map.Entry<UUID, CompetitionEventService.MemberView> member : events.members().entrySet()) {
                        if (member.getValue().state() == CompetitionEventService.MemberState.PVP_ACTIVE
                                && !isActivePvpFighter(member.getKey())) {
                            events.setState(member.getKey(), CompetitionEventService.MemberState.PVP_QUEUED);
                        }
                    }
                } else {
                    pvpQueue.prepareNext(System.currentTimeMillis());
                }
                ForgeSoloFabric.LOGGER.info("Recovered PvP tournament bracket with {} entrants.", entrants.size());
            } catch (RuntimeException exception) {
                ForgeSoloFabric.LOGGER.error("Unable to recover PvP tournament bracket; event remains open for safe manual closure.", exception);
                pvpQueue = null;
            }
            return;
        }
        if (events.eventType().orElse(null) != CompetitionEventService.EventType.BUILDING) return;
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
        return state == CompetitionEventService.MemberState.BUILDER
                || state == CompetitionEventService.MemberState.PVP_ACTIVE
                || state == CompetitionEventService.MemberState.PVP_ADVANCED
                ? GameType.CREATIVE : GameType.SPECTATOR;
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
