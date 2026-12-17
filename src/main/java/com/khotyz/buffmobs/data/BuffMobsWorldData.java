package com.khotyz.buffmobs.data;

import com.khotyz.buffmobs.BuffMobsMod;
import com.mojang.datafixers.util.Pair;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.DynamicOps;
import com.mojang.serialization.RecordBuilder;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.function.Consumer;

public class BuffMobsWorldData extends SavedData {

    private static final Identifier DATA_NAME = Identifier.fromNamespaceAndPath("buffmobs", "world_data");
    private static final Codec<MobState> MOB_STATE_CODEC = RecordCodecBuilder.create(instance -> instance.group(
            Codec.BOOL.fieldOf("eliteEvaluated").orElse(false).forGetter(MobState::eliteEvaluated),
            Codec.BOOL.fieldOf("elite").orElse(false).forGetter(MobState::elite),
            Codec.BOOL.fieldOf("eliteGeneratedName").orElse(false).forGetter(MobState::eliteGeneratedName),
            Codec.BOOL.fieldOf("eliteNotified").orElse(false).forGetter(MobState::eliteNotified),
            Codec.BOOL.fieldOf("traitEvaluated").orElse(false).forGetter(MobState::traitEvaluated),
            Codec.STRING.fieldOf("trait").orElse("").forGetter(MobState::trait),
            Codec.BOOL.fieldOf("armorEvaluated").orElse(false).forGetter(MobState::armorEvaluated),
            Codec.INT.fieldOf("armorSlotsMask").orElse(0).forGetter(MobState::armorSlotsMask),
            Codec.BOOL.fieldOf("summonedMinion").orElse(false).forGetter(MobState::summonedMinion),
            Codec.BOOL.fieldOf("lastStandUsed").orElse(false).forGetter(MobState::lastStandUsed),
            Codec.LONG.fieldOf("lastTeleportTick").orElse(-100000L).forGetter(MobState::lastTeleportTick),
            Codec.LONG.fieldOf("nextSummonTick").orElse(0L).forGetter(MobState::nextSummonTick),
            Codec.STRING.listOf().fieldOf("summonedMinions").orElse(List.of()).forGetter(MobState::summonedMinions),
            Codec.LONG.fieldOf("packLastPullTick").orElse(Long.MIN_VALUE).forGetter(MobState::packLastPullTick),
            Codec.BOOL.fieldOf("bloodMoonGlowing").orElse(false).forGetter(MobState::bloodMoonGlowing),
            Codec.LONG.fieldOf("lastSeen").orElse(0L).forGetter(MobState::lastSeen)
    ).apply(instance, MobState::new));

    /**
     * Linear-time map codec. The stock Codec.unboundedMap decodes into an Object2ObjectArrayMap using
     * putIfAbsent, which is O(n^2) and froze the server for tens of seconds on saves with ~70k entries.
     * Malformed entries are skipped instead of failing the whole file.
     */
    private static final Codec<Map<String, MobState>> MOB_STATES_CODEC = new Codec<>() {
        @Override
        public <T> DataResult<Pair<Map<String, MobState>, T>> decode(DynamicOps<T> ops, T input) {
            Map<String, MobState> out = new HashMap<>();
            DataResult<java.util.function.Consumer<java.util.function.BiConsumer<T, T>>> entries = ops.getMapEntries(input);
            if (entries.result().isEmpty()) return DataResult.success(Pair.of(out, input));
            entries.result().get().accept((k, v) -> {
                String key = ops.getStringValue(k).result().orElse(null);
                if (key == null) return;
                MobState state = MOB_STATE_CODEC.parse(ops, v).result().orElse(null);
                if (state != null) out.put(key, state);
            });
            return DataResult.success(Pair.of(out, input));
        }

        @Override
        public <T> DataResult<T> encode(Map<String, MobState> input, DynamicOps<T> ops, T prefix) {
            RecordBuilder<T> builder = ops.mapBuilder();
            for (Map.Entry<String, MobState> e : input.entrySet()) {
                builder.add(ops.createString(e.getKey()), MOB_STATE_CODEC.encodeStart(ops, e.getValue()));
            }
            return builder.build(prefix);
        }

        @Override
        public String toString() {
            return "BuffMobsMobStates";
        }
    };

    private static final long STALE_AFTER_MILLIS = 14L * 24 * 60 * 60 * 1000;
    private static final int MAX_MOB_STATES = 20_000;

    public static final Codec<BuffMobsWorldData> CODEC = RecordCodecBuilder.create(instance -> instance.group(
            Codec.LONG.fieldOf("scalingDayOffset").orElse(0L).forGetter(data -> data.scalingDayOffset),
            Codec.LONG.fieldOf("lastBloodMoonDay").orElse(0L).forGetter(data -> data.lastBloodMoonDay),
            Codec.LONG.fieldOf("bloodMoonActiveDay").orElse(-1L).forGetter(data -> data.bloodMoonActiveDay),
            Codec.INT.fieldOf("playerDeaths").orElse(0).forGetter(data -> data.playerDeaths),
            Codec.INT.fieldOf("playerMobKills").orElse(0).forGetter(data -> data.playerMobKills),
            MOB_STATES_CODEC.fieldOf("mobStates").orElse(Map.of()).forGetter(data -> data.mobStates)
    ).apply(instance, BuffMobsWorldData::new));

    private static final SavedDataType<BuffMobsWorldData> TYPE =
            new SavedDataType<>(DATA_NAME, BuffMobsWorldData::new, CODEC, null);
    private static final Map<MinecraftServer, BuffMobsWorldData> FALLBACK = new WeakHashMap<>();
    private static boolean failureLogged;

    private long scalingDayOffset;
    private long lastBloodMoonDay;
    private long bloodMoonActiveDay = -1L;
    private int playerDeaths;
    private int playerMobKills;
    private final Map<String, MobState> mobStates = new HashMap<>();

    public BuffMobsWorldData() {
    }

    private BuffMobsWorldData(long scalingDayOffset, long lastBloodMoonDay, long bloodMoonActiveDay,
                              int playerDeaths, int playerMobKills, Map<String, MobState> mobStates) {
        this.scalingDayOffset = scalingDayOffset;
        this.lastBloodMoonDay = lastBloodMoonDay;
        this.bloodMoonActiveDay = bloodMoonActiveDay;
        this.playerDeaths = playerDeaths;
        this.playerMobKills = playerMobKills;
        mobStates.forEach((key, value) -> this.mobStates.put(key, value.copy()));
    }

    public static synchronized BuffMobsWorldData get(MinecraftServer server) {
        if (server == null) return null;
        ServerLevel overworld = server.overworld();
        if (overworld == null) return null;
        try {
            BuffMobsWorldData loaded = overworld.getDataStorage().computeIfAbsent(TYPE);
            if (loaded != null) return loaded;
        } catch (Throwable t) {
            if (!failureLogged) {
                failureLogged = true;
                BuffMobsMod.LOGGER.error("[BuffMobs] Failed to access world data, using transient data", t);
            }
        }
        return FALLBACK.computeIfAbsent(server, key -> new BuffMobsWorldData());
    }

    public static BuffMobsWorldData get(Level level) {
        if (!(level instanceof ServerLevel serverLevel)) return null;
        return get(serverLevel.getServer());
    }

    public long getScalingDayOffset() {
        return scalingDayOffset;
    }

    public void setScalingDayOffset(long scalingDayOffset) {
        this.scalingDayOffset = scalingDayOffset;
        setDirty();
    }

    public long getLastBloodMoonDay() {
        return lastBloodMoonDay;
    }

    public void setLastBloodMoonDay(long lastBloodMoonDay) {
        this.lastBloodMoonDay = lastBloodMoonDay;
        setDirty();
    }

    public long getBloodMoonActiveDay() {
        return bloodMoonActiveDay;
    }

    public void setBloodMoonActiveDay(long bloodMoonActiveDay) {
        this.bloodMoonActiveDay = bloodMoonActiveDay;
        setDirty();
    }

    public int getPlayerDeaths() {
        return playerDeaths;
    }

    public int getPlayerMobKills() {
        return playerMobKills;
    }

    public void incrementPlayerDeaths() {
        playerDeaths++;
        setDirty();
    }

    public void incrementPlayerMobKills() {
        playerMobKills++;
        setDirty();
    }

    public void resetAdaptiveCounters() {
        playerDeaths = 0;
        playerMobKills = 0;
        setDirty();
    }

    public MobState getMobState(UUID uuid) {
        MobState state = mobStates.get(uuid.toString());
        return state == null ? new MobState() : state.copy();
    }

    public void updateMobState(UUID uuid, Consumer<MobState> update) {
        MobState state = getMobState(uuid);
        update.accept(state);
        state.touch();
        mobStates.put(uuid.toString(), state);
        setDirty();
    }

    public void removeMobState(UUID uuid) {
        if (mobStates.remove(uuid.toString()) != null) setDirty();
    }

    public void resetMobState(UUID uuid) {
        updateMobState(uuid, MobState::resetGameplayState);
    }

    public int mobStateCount() {
        return mobStates.size();
    }

    /**
     * Drops per-mob entries that no longer belong to a live mob. Entries of currently loaded mobs are refreshed.
     * Legacy entries (written before lastSeen existed) that are not loaded and carry no real gameplay data are
     * discarded immediately; the rest are kept until they have gone unseen for STALE_AFTER_MILLIS.
     */
    public int sweepMobStates(Set<String> loadedUuids) {
        long now = System.currentTimeMillis();
        int removed = 0;
        boolean changed = false;
        Iterator<Map.Entry<String, MobState>> it = mobStates.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, MobState> entry = it.next();
            MobState state = entry.getValue();
            if (loadedUuids.contains(entry.getKey())) {
                if (now - state.lastSeen() > 60_000L) {
                    state.touch();
                    changed = true;
                }
            } else if (state.lastSeen() <= 0L) {
                if (state.isTrivial()) {
                    it.remove();
                    removed++;
                } else {
                    state.touch();
                    changed = true;
                }
            } else if (now - state.lastSeen() > STALE_AFTER_MILLIS) {
                it.remove();
                removed++;
            }
        }
        if (mobStates.size() > MAX_MOB_STATES) {
            List<Map.Entry<String, MobState>> candidates = new ArrayList<>();
            for (Map.Entry<String, MobState> entry : mobStates.entrySet()) {
                if (!loadedUuids.contains(entry.getKey())) candidates.add(entry);
            }
            candidates.sort((a, b) -> Long.compare(a.getValue().lastSeen(), b.getValue().lastSeen()));
            int toRemove = mobStates.size() - MAX_MOB_STATES;
            for (int i = 0; i < toRemove && i < candidates.size(); i++) {
                mobStates.remove(candidates.get(i).getKey());
                removed++;
            }
        }
        if (removed > 0 || changed) setDirty();
        return removed;
    }

    /** Runs the sweep against every mob currently loaded in any dimension. */
    public static void sweep(MinecraftServer server) {
        BuffMobsWorldData data = get(server);
        if (data == null) return;
        Set<String> loaded = new HashSet<>();
        for (ServerLevel level : server.getAllLevels()) {
            for (Entity entity : level.getAllEntities()) {
                if (entity instanceof Mob mob && !mob.isRemoved()) loaded.add(mob.getUUID().toString());
            }
        }
        int before = data.mobStateCount();
        int removed = data.sweepMobStates(loaded);
        if (removed > 0) {
            BuffMobsMod.LOGGER.info("[BuffMobs] Pruned {} stale mob states ({} -> {})", removed, before, data.mobStateCount());
        }
    }

    public void clearMobStates() {
        if (mobStates.isEmpty()) return;
        mobStates.clear();
        setDirty();
    }

    public static final class MobState {
        private boolean eliteEvaluated;
        private boolean elite;
        private boolean eliteGeneratedName;
        private boolean eliteNotified;
        private boolean traitEvaluated;
        private String trait;
        private boolean armorEvaluated;
        private int armorSlotsMask;
        private boolean summonedMinion;
        private boolean lastStandUsed;
        private long lastTeleportTick;
        private long nextSummonTick;
        private List<String> summonedMinions;
        private long packLastPullTick;
        private boolean bloodMoonGlowing;
        private long lastSeen;

        public MobState() {
            this(false, false, false, false, false, "", false, 0, false, false,
                    -100000L, 0L, List.of(), Long.MIN_VALUE, false, 0L);
        }

        private MobState(boolean eliteEvaluated, boolean elite, boolean eliteGeneratedName, boolean eliteNotified,
                        boolean traitEvaluated, String trait, boolean armorEvaluated, int armorSlotsMask, boolean summonedMinion,
                        boolean lastStandUsed, long lastTeleportTick, long nextSummonTick,
                        List<String> summonedMinions, long packLastPullTick, boolean bloodMoonGlowing, long lastSeen) {
            this.eliteEvaluated = eliteEvaluated;
            this.elite = elite;
            this.eliteGeneratedName = eliteGeneratedName;
            this.eliteNotified = eliteNotified;
            this.traitEvaluated = traitEvaluated;
            this.trait = trait == null ? "" : trait;
            this.armorEvaluated = armorEvaluated;
            this.armorSlotsMask = armorSlotsMask;
            this.summonedMinion = summonedMinion;
            this.lastStandUsed = lastStandUsed;
            this.lastTeleportTick = lastTeleportTick;
            this.nextSummonTick = nextSummonTick;
            this.summonedMinions = new ArrayList<>(summonedMinions == null ? List.of() : summonedMinions);
            this.packLastPullTick = packLastPullTick;
            this.bloodMoonGlowing = bloodMoonGlowing;
            this.lastSeen = lastSeen;
        }

        public boolean eliteEvaluated() { return eliteEvaluated; }
        public boolean elite() { return elite; }
        public boolean eliteGeneratedName() { return eliteGeneratedName; }
        public boolean eliteNotified() { return eliteNotified; }
        public boolean traitEvaluated() { return traitEvaluated; }
        public String trait() { return trait; }
        public boolean armorEvaluated() { return armorEvaluated; }
        public int armorSlotsMask() { return armorSlotsMask; }
        public boolean summonedMinion() { return summonedMinion; }
        public boolean lastStandUsed() { return lastStandUsed; }
        public long lastTeleportTick() { return lastTeleportTick; }
        public long nextSummonTick() { return nextSummonTick; }
        public List<String> summonedMinions() { return List.copyOf(summonedMinions); }
        public long packLastPullTick() { return packLastPullTick; }
        public boolean bloodMoonGlowing() { return bloodMoonGlowing; }
        public long lastSeen() { return lastSeen; }
        private void touch() { lastSeen = System.currentTimeMillis(); }

        /** True when the state holds nothing that cannot simply be re-rolled for a mob. */
        private boolean isTrivial() {
            return !elite && trait.isEmpty() && armorSlotsMask == 0 && !summonedMinion && !lastStandUsed
                    && summonedMinions.isEmpty() && !bloodMoonGlowing;
        }

        public void setEliteEvaluated(boolean value) { eliteEvaluated = value; }
        public void setElite(boolean value) { elite = value; }
        public void setEliteGeneratedName(boolean value) { eliteGeneratedName = value; }
        public void setEliteNotified(boolean value) { eliteNotified = value; }
        public void setTraitEvaluated(boolean value) { traitEvaluated = value; }
        public void setTrait(String value) { trait = value == null ? "" : value; }
        public void setArmorEvaluated(boolean value) { armorEvaluated = value; }
        public void setArmorSlotsMask(int value) { armorSlotsMask = value & 15; }
        public void setSummonedMinion(boolean value) { summonedMinion = value; }
        public void setLastStandUsed(boolean value) { lastStandUsed = value; }
        public void setLastTeleportTick(long value) { lastTeleportTick = value; }
        public void setNextSummonTick(long value) { nextSummonTick = value; }
        public void setSummonedMinions(List<String> value) { summonedMinions = new ArrayList<>(value); }
        public void addSummonedMinion(UUID uuid) { summonedMinions.add(uuid.toString()); }
        public void removeSummonedMinion(UUID uuid) { summonedMinions.remove(uuid.toString()); }
        public void setPackLastPullTick(long value) { packLastPullTick = value; }
        public void setBloodMoonGlowing(boolean value) { bloodMoonGlowing = value; }

        private void resetGameplayState() {
            eliteEvaluated = false;
            elite = false;
            eliteGeneratedName = false;
            eliteNotified = false;
            traitEvaluated = false;
            trait = "";
            armorEvaluated = false;
            armorSlotsMask = 0;
            summonedMinion = false;
            lastStandUsed = false;
            lastTeleportTick = -100000L;
            nextSummonTick = 0L;
            summonedMinions.clear();
            packLastPullTick = Long.MIN_VALUE;
        }

        private MobState copy() {
            return new MobState(eliteEvaluated, elite, eliteGeneratedName, eliteNotified, traitEvaluated, trait,
                    armorEvaluated, armorSlotsMask, summonedMinion, lastStandUsed, lastTeleportTick, nextSummonTick,
                    summonedMinions, packLastPullTick, bloodMoonGlowing, lastSeen);
        }
    }
}
