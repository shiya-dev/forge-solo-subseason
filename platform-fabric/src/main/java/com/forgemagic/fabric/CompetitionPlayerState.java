package com.forgemagic.fabric;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.commands.arguments.NbtPathArgument;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.TagParser;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.storage.ProblemReporter;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;

import java.util.Set;

/**
 * Captures the complete player NBT plus the original dimension and game mode.
 * The serialized snapshot is stored by CompetitionEventService before the
 * player is moved or their inventory is changed.
 */
public final class CompetitionPlayerState {
    private static final String DIMENSION = "forge_competition_return_dimension";
    private static final String X = "forge_competition_return_x";
    private static final String Y = "forge_competition_return_y";
    private static final String Z = "forge_competition_return_z";
    private static final String YAW = "forge_competition_return_yaw";
    private static final String PITCH = "forge_competition_return_pitch";
    private static final String GAME_MODE = "forge_competition_return_game_mode";

    private CompetitionPlayerState() { }

    public static String capture(ServerPlayer player) {
        TagValueOutput output = TagValueOutput.createWithContext(
                ProblemReporter.DISCARDING, player.registryAccess());
        player.saveWithoutId(output);
        CompoundTag tag = output.buildResult();
        tag.putString(DIMENSION, player.level().dimension().identifier().toString());
        tag.putDouble(X, player.getX());
        tag.putDouble(Y, player.getY());
        tag.putDouble(Z, player.getZ());
        tag.putFloat(YAW, player.getYRot());
        tag.putFloat(PITCH, player.getXRot());
        tag.putString(GAME_MODE, player.gameMode.getGameModeForPlayer().getSerializedName());
        return tag.toString();
    }

    /**
     * Restores inventory, health, food, effects, experience and other saved
     * player data, then returns the player to their original world and mode.
     */
    public static boolean restore(ServerPlayer player, MinecraftServer server, String serializedSnapshot) {
        final CompoundTag tag;
        try {
            tag = TagParser.parseTag(serializedSnapshot);
        } catch (CommandSyntaxException exception) {
            throw new IllegalArgumentException("Stored competition player snapshot is invalid.", exception);
        }

        String dimensionId = tag.getStringOr(DIMENSION, "minecraft:overworld");
        double x = tag.getDoubleOr(X, 0.5);
        double y = tag.getDoubleOr(Y, 80.0);
        double z = tag.getDoubleOr(Z, 0.5);
        float yaw = tag.getFloatOr(YAW, 0.0f);
        float pitch = tag.getFloatOr(PITCH, 0.0f);
        GameType gameType = GameType.byName(tag.getStringOr(GAME_MODE, "survival"), GameType.SURVIVAL);

        ResourceKey<net.minecraft.world.level.Level> dimension =
                ResourceKey.create(Registries.DIMENSION, Identifier.parse(dimensionId));
        ServerLevel destination = server.getLevel(dimension);
        if (destination == null) return false;

        tag.remove(DIMENSION);
        tag.remove(X);
        tag.remove(Y);
        tag.remove(Z);
        tag.remove(YAW);
        tag.remove(PITCH);
        tag.remove(GAME_MODE);

        player.load(TagValueInput.create(ProblemReporter.DISCARDING, player.registryAccess(), tag));
        boolean teleported = player.teleportTo(destination, x, y, z, Set.of(), yaw, pitch, true);
        player.setGameMode(gameType);
        return teleported;
    }
}
