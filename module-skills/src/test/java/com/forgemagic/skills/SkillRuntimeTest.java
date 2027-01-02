package com.forgemagic.skills;

import static org.junit.jupiter.api.Assertions.*;

import com.forgemagic.api.*;
import java.time.*;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class SkillRuntimeTest {
    @Test
    void insufficientManaDoesNotStartCooldown() {
        var runtime = new SkillRuntime(Clock.fixed(Instant.EPOCH, ZoneOffset.UTC));
        var player = UUID.randomUUID();
        var skill = new SkillDefinition("heal", SkillTier.COMMON, 40, 20, 1);
        runtime.setMana(player, new ManaState(0, 100));

        assertFalse(runtime.cast(player, skill, 1, 1, 0, 0));
        assertEquals(0, runtime.mana(player).current(), 0.01);
        assertEquals(0L, runtime.cooldownRemainingMillis(player, skill.id()));
    }

    @Test
    void successfulCastConsumesManaAndCooldownBlocksRepeat() {
        var runtime = new SkillRuntime(Clock.fixed(Instant.EPOCH, ZoneOffset.UTC));
        var player = UUID.randomUUID();
        var skill = new SkillDefinition("heal", SkillTier.COMMON, 10, 20, 1);
        runtime.setMana(player, new ManaState(100, 100));

        assertTrue(runtime.cast(player, skill, 1, 1, 0, 0));
        assertFalse(runtime.cast(player, skill, 1, 1, 0, 0));
        assertEquals(90, runtime.mana(player).current(), 0.01);
    }

    @Test
    void appliesTwentyPercentBaselineCooldownReduction() {
        var runtime = new SkillRuntime(Clock.fixed(Instant.EPOCH, ZoneOffset.UTC));
        var player = UUID.randomUUID();
        var skill = new SkillDefinition("quick_heal", SkillTier.COMMON, 10, 20, 1);
        runtime.setMana(player, new ManaState(100, 100));

        assertTrue(runtime.cast(player, skill, 1, 1, 0, 0));
        assertEquals(16_000L, runtime.cooldownRemainingMillis(player, skill.id()));
    }
}
