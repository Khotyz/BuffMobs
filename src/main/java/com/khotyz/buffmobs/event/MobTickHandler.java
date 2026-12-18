package com.khotyz.buffmobs.event;

import com.khotyz.buffmobs.util.Guard;
import com.khotyz.buffmobs.BuffMobsMod;
import com.khotyz.buffmobs.config.BuffMobsConfig;
import com.khotyz.buffmobs.data.BuffMobsWorldData;
import com.khotyz.buffmobs.util.CombatDraftHandler;
import com.khotyz.buffmobs.util.MobArmorManager;
import com.khotyz.buffmobs.util.MobBuffUtil;
import com.khotyz.buffmobs.util.RangedMobAIManager;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.resources.ResourceKey;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;
import net.neoforged.neoforge.event.entity.EntityLeaveLevelEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.tick.LevelTickEvent;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

public class MobTickHandler {
    private static final Set<UUID> INITIALIZED_MOBS = new HashSet<>();
    private static final Set<UUID> PENDING_INIT = new HashSet<>();
    private static final Map<String, Long> lastScalingInterval = new HashMap<>();
    private static final AtomicBoolean REINIT_REQUESTED = new AtomicBoolean();
    private static int globalTickCounter = 0;
    private static boolean initialScanDone = false;

    @SubscribeEvent
    public void onServerStarted(ServerStartedEvent event) {
        try {
            INITIALIZED_MOBS.clear();
            PENDING_INIT.clear();
            lastScalingInterval.clear();
            initialScanDone = false;
            BloodMoonHandler.clearCaches();
            int count = 0;
            for (ServerLevel world : event.getServer().getAllLevels()) {
                for (Entity entity : world.getAllEntities()) {
                    if (entity instanceof Mob mob) {
                        initializeMob(mob, true);
                        count++;
                    }
                }
            }
            BuffMobsMod.LOGGER.info("[BuffMobs] Initialized {} existing mobs on startup", count);
            initialScanDone = true;
        } catch (Throwable throwable) {
            Guard.report("MobTickHandler.onServerStarted", throwable);
        }
    }

    @SubscribeEvent
    public void onEntityJoin(EntityJoinLevelEvent event) {
        try {
            if (event.getLevel().isClientSide()) return;
            if (!(event.getEntity() instanceof Mob mob)) return;
            if (!INITIALIZED_MOBS.contains(mob.getUUID())) PENDING_INIT.add(mob.getUUID());
        } catch (Throwable throwable) {
            Guard.report("MobTickHandler.onEntityJoin", throwable);
        }
    }

    @SubscribeEvent
    public void onEntityLeave(EntityLeaveLevelEvent event) {
        try {
            if (!(event.getEntity() instanceof Mob mob)) return;
            UUID uuid = mob.getUUID();
            INITIALIZED_MOBS.remove(uuid);
            PENDING_INIT.remove(uuid);
            RangedMobAIManager.cleanup(mob);
            CombatDraftHandler.onMobRemoved(mob);
            EliteMobHandler.onMobRemoved(mob);
            TraitsHandler.onMobRemoved(mob);
            SpecialAbilityHandler.onMobRemoved(mob);
            PackAggressionHandler.onMobRemoved(mob);
            MobArmorManager.onMobRemoved(mob);
            Entity.RemovalReason reason = mob.getRemovalReason();
            if (reason != null && reason.shouldDestroy()) {
                BuffMobsWorldData data = BuffMobsWorldData.get(mob.level());
                if (data != null) data.removeMobState(uuid);
            }
        } catch (Throwable throwable) {
            Guard.report("MobTickHandler.onEntityLeave", throwable);
        }
    }

    @SubscribeEvent
    public void onWorldTick(LevelTickEvent.Post event) {
        try {
            if (!BuffMobsConfig.INSTANCE.enabled.get()) return;
            if (!(event.getLevel() instanceof ServerLevel serverLevel)) return;

            if (REINIT_REQUESTED.getAndSet(false)) {
                INITIALIZED_MOBS.clear();
                PENDING_INIT.clear();
            }

            globalTickCounter++;

            if (!PENDING_INIT.isEmpty()) {
                for (Entity e : serverLevel.getAllEntities()) {
                    if (!(e instanceof Mob mob) || mob.isRemoved()) continue;
                    if (PENDING_INIT.contains(mob.getUUID())) {
                        PENDING_INIT.remove(mob.getUUID());
                        initializeMob(mob, false);
                    }
                }
                PENDING_INIT.clear();
            }

            if (globalTickCounter % 20 == 0) {
                boolean scalingIntervalChanged = checkScalingIntervalChanged(serverLevel);

                for (Entity e : serverLevel.getAllEntities()) {
                    if (!(e instanceof Mob mob) || mob.isRemoved()) continue;
                    UUID uuid = mob.getUUID();
                    if (!INITIALIZED_MOBS.contains(uuid)) {
                        initializeMob(mob, false);
                    } else if (scalingIntervalChanged) {
                        try {
                            MobBuffUtil.applyBuffs(mob);
                            RangedMobAIManager.updateMobBehavior(mob);
                            MobBuffUtil.refreshInfiniteEffects(mob);
                            CombatDraftHandler.tick(mob);
                            MobBuffUtil.enforceDimensionMaxHealth(mob);
                            EliteMobHandler.tick(mob);
                            TraitsHandler.tick(mob);
                            SpecialAbilityHandler.tick(mob);
                        } catch (Exception ex) {
                            BuffMobsMod.LOGGER.warn("[BuffMobs] Error reapplying buffs on scaling change", ex);
                        }
                    } else {
                        try {
                            RangedMobAIManager.updateMobBehavior(mob);
                            MobBuffUtil.refreshInfiniteEffects(mob);
                            CombatDraftHandler.tick(mob);
                            MobBuffUtil.enforceDimensionMaxHealth(mob);
                            EliteMobHandler.tick(mob);
                            TraitsHandler.tick(mob);
                            SpecialAbilityHandler.tick(mob);
                        } catch (Exception ex) {
                            BuffMobsMod.LOGGER.warn("[BuffMobs] Error updating mob behavior", ex);
                        }
                    }
                }
            }
        } catch (Throwable throwable) {
            Guard.report("MobTickHandler.onWorldTick", throwable);
        }
    }

    private static boolean checkScalingIntervalChanged(ServerLevel serverLevel) {
        if (!BuffMobsConfig.INSTANCE.dayScaling.enabled.get()) return false;

        long days = MobBuffUtil.getEffectiveDays(serverLevel);
        int interval = Math.max(1, BuffMobsConfig.INSTANCE.dayScaling.interval.get());
        long currentInterval = days / interval;

        ResourceKey<net.minecraft.world.level.Level> dimKey = serverLevel.dimension();
        String dimKeyStr = com.khotyz.buffmobs.util.DimensionUtil.getDimensionId(serverLevel);
        Long lastInterval = lastScalingInterval.get(dimKeyStr);

        if (lastInterval != null && currentInterval < lastInterval) {
            lastScalingInterval.put(dimKeyStr, currentInterval);
            return false;
        }

        if (lastInterval == null || currentInterval > lastInterval) {
            lastScalingInterval.put(dimKeyStr, currentInterval);
            if (lastInterval != null) {
                BuffMobsMod.LOGGER.info("[BuffMobs] Day scaling interval changed to {} in {}, reapplying buffs",
                        currentInterval, dimKey);
                return true;
            }
        }
        return false;
    }

    private static void initializeMob(Mob mob, boolean forceReapply) {
        BloodMoonHandler.onMobLoaded(mob);
        if (!BuffMobsConfig.INSTANCE.enabled.get()) {
            MobBuffUtil.removeAllModifiers(mob);
            MobBuffUtil.removeAllBuffEffects(mob);
            RangedMobAIManager.cleanup(mob);
            EliteMobHandler.deactivateMob(mob);
            TraitsHandler.deactivateMob(mob);
            return;
        }
        UUID uuid = mob.getUUID();
        if (!forceReapply && INITIALIZED_MOBS.contains(uuid)) return;
        try {
            if (MobBuffUtil.isValidMob(mob)) {
                MobBuffUtil.applyBuffs(mob);
                RangedMobAIManager.initializeMob(mob);
                CombatDraftHandler.onMobInitialized(mob);
                MobArmorManager.equipArmor(mob);
                EliteMobHandler.onMobInitialized(mob);
                TraitsHandler.onMobInitialized(mob);
                SpecialAbilityHandler.onMobInitialized(mob);
                INITIALIZED_MOBS.add(uuid);
                BuffMobsMod.LOGGER.debug("[BuffMobs] Buffed: {}", mob.getType().getDescriptionId());
            } else {
                MobBuffUtil.applyBuffs(mob);
            }
        } catch (Exception e) {
            BuffMobsMod.LOGGER.error("[BuffMobs] Failed to initialize mob: {}", mob.getType(), e);
        }
    }

    public static int getInitializedCount() {
        return INITIALIZED_MOBS.size();
    }

    public static boolean isInitialized(UUID uuid) {
        return INITIALIZED_MOBS.contains(uuid);
    }

    public static void reinitializeMob(Mob mob) {
        initializeMob(mob, true);
    }

    public static void markInitialized(Mob mob) {
        INITIALIZED_MOBS.add(mob.getUUID());
        PENDING_INIT.remove(mob.getUUID());
    }

    public static void clearCaches() {
        INITIALIZED_MOBS.clear();
        PENDING_INIT.clear();
        lastScalingInterval.clear();
    }

    public static void forceReinitAll() {
        INITIALIZED_MOBS.clear();
        PENDING_INIT.clear();
    }

    public static void requestReinit() {
        REINIT_REQUESTED.set(true);
    }
}
