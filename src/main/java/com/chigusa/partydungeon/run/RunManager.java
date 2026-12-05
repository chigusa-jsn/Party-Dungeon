package com.chigusa.partydungeon.run;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import javax.annotation.Nullable;

import com.chigusa.partydungeon.PDConfig;
import com.chigusa.partydungeon.PDDimensions;
import com.chigusa.partydungeon.PartyDungeon;
import com.chigusa.partydungeon.data.ClearCondition;
import com.chigusa.partydungeon.data.DungeonDef;
import com.chigusa.partydungeon.data.PDData;
import com.chigusa.partydungeon.data.ReturnInfo;
import com.chigusa.partydungeon.data.SpawnPoint;
import com.chigusa.partydungeon.job.BlockJobs;
import com.chigusa.partydungeon.party.PartyManager;
import com.chigusa.partydungeon.template.DungeonTemplate;
import com.chigusa.partydungeon.util.Msg;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobSpawnType;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.GameType;
import net.minecraft.world.phys.AABB;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;

/**
 * 挑戦用の部屋と、挑戦（ラン）の管理。
 *
 * 流れ: 空き部屋を確保 → 設計図から少しずつ組み立て → 全員をテレポート → 敵を出す
 * → クリア判定 → 数秒後に元の場所へ戻す → 部屋を片付けて空きに戻す
 */
public final class RunManager {

    public enum State {
        PREPARING, ACTIVE, CLEARED
    }

    /** 共用の部屋 */
    public static final class Room {
        public final int index;
        public final BlockPos origin;
        @Nullable
        public Run run;
        /** 片付け中 */
        public boolean cleaning;

        Room(int index) {
            this.index = index;
            this.origin = PDDimensions.roomOrigin(index);
        }

        public boolean isFree() {
            return run == null && !cleaning;
        }
    }

    /** 出現ポイント1つぶんの状態 */
    static final class SpawnState {
        final SpawnPoint point;
        boolean triggered;
        final List<UUID> mobs = new ArrayList<>();

        SpawnState(SpawnPoint point) {
            this.point = point;
        }
    }

    /** 1回の挑戦 */
    public static final class Run {
        public final DungeonDef def;
        public final com.chigusa.partydungeon.data.Difficulty difficulty;
        /** クリアしたときに決まった報酬（元の場所に戻ってから渡す） */
        final Map<UUID, List<net.minecraft.world.item.ItemStack>> pendingRewards = new HashMap<>();
        final DungeonTemplate tpl;
        public final Room room;
        public final Set<UUID> members = new LinkedHashSet<>();
        /** 最初に入ったメンバー（ランキングと待ち時間用。途中で倒れても残す） */
        public final List<UUID> roster = new ArrayList<>();
        /** 製作者のテストプレイ（ランキング・待ち時間なし） */
        public boolean test;
        public State state = State.PREPARING;
        long startTick;
        long clearTick;
        long returnTick;
        final List<SpawnState> spawns = new ArrayList<>();
        final Set<UUID> deadMobs = new java.util.HashSet<>();
        final Map<UUID, Entity> mobRefs = new HashMap<>();
        /** 宝箱の中身：「プレイヤー|位置」→ 中身 */
        final Map<String, net.minecraft.world.SimpleContainer> chests = new HashMap<>();
        /** ボス部屋の扉の場所（部屋の角からの位置） */
        final List<BlockPos> doors = new ArrayList<>();
        boolean doorsClosed;
        boolean bossMusic;
        int lastCountdown = -1;
        /** 敵ごとの、最後にいた安全な場所（壁に埋まったり外に出たら戻す） */
        final Map<UUID, net.minecraft.world.phys.Vec3> safePos = new HashMap<>();

        Run(DungeonDef def, com.chigusa.partydungeon.data.Difficulty difficulty, DungeonTemplate tpl, Room room) {
            this.def = def;
            this.difficulty = difficulty;
            this.tpl = tpl;
            this.room = room;
            for (SpawnPoint sp : def.spawns) {
                spawns.add(new SpawnState(sp));
            }
        }

        BlockPos world(BlockPos rel) {
            return room.origin.offset(rel);
        }

        AABB box() {
            BlockPos o = room.origin;
            return new AABB(o.getX(), o.getY(), o.getZ(),
                    o.getX() + tpl.sizeX, o.getY() + tpl.sizeY, o.getZ() + tpl.sizeZ);
        }
    }

    private static final List<Room> ROOMS = new ArrayList<>();
    private static final Map<UUID, Run> BY_PLAYER = new HashMap<>();
    private static final Map<UUID, Run> BY_MOB = new HashMap<>();
    /** 死んだときに預かった持ち物 */
    private static final Map<UUID, net.minecraft.nbt.ListTag> SAVED_INV = new HashMap<>();
    private static final Map<UUID, int[]> SAVED_XP = new HashMap<>();
    private static final Map<UUID, Float> SAVED_XP_PROGRESS = new HashMap<>();
    private static int tickCounter;

    /** 順番待ち（部屋が空くのを待っているパーティ） */
    public record Waiting(UUID leader, String dungeonId, com.chigusa.partydungeon.data.Difficulty difficulty,
            boolean test) {
    }

    private static final List<Waiting> QUEUE = new ArrayList<>();

    /** 順番待ちの何番目か（1〜）。並んでいなければ 0 */
    public static int queuePos(UUID leader) {
        for (int i = 0; i < QUEUE.size(); i++) {
            if (QUEUE.get(i).leader().equals(leader)) {
                return i + 1;
            }
        }
        return 0;
    }

    public static int queueSize() {
        return QUEUE.size();
    }

    /** 順番待ちをやめる */
    public static boolean cancelQueue(UUID leader) {
        return QUEUE.removeIf(w -> w.leader().equals(leader));
    }

    /** 部屋が空いていれば、先頭のパーティから始める */
    private static void tickQueue(MinecraftServer server) {
        while (!QUEUE.isEmpty()) {
            Waiting w = QUEUE.get(0);
            ServerPlayer leader = server.getPlayerList().getPlayer(w.leader());
            DungeonDef d = PDData.get(server).dungeons.get(w.dungeonId());
            if (leader == null || d == null || !d.published || !PartyManager.canLead(w.leader())
                    || isInRun(w.leader())) {
                QUEUE.remove(0);
                if (leader != null) {
                    Msg.warn(leader, "順番待ちが取り消されました。");
                }
                continue;
            }
            if (findRoom(d) == null) {
                return;
            }
            QUEUE.remove(0);
            Msg.ok(leader, "部屋が空きました！「" + d.name + "」を始めます。");
            start(server, leader, d, w.difficulty(), w.test());
            for (int i = 0; i < QUEUE.size(); i++) {
                ServerPlayer next = server.getPlayerList().getPlayer(QUEUE.get(i).leader());
                if (next != null) {
                    next.displayClientMessage(net.minecraft.network.chat.Component.literal(
                            "順番待ち: あと " + (i + 1) + " 組"), true);
                }
            }
            return;
        }
    }

    /** 空いている部屋（このダンジョンの同時上限も見る）。なければ null */
    @Nullable
    private static Room findRoom(DungeonDef d) {
        int cap = PDConfig.ROOMS_PER_DUNGEON.get();
        if (cap > 0 && activeCount(d.id) >= cap) {
            return null;
        }
        int max = PDConfig.ROOM_COUNT.get();
        for (Room r : rooms()) {
            if (r.index < max && r.isFree()) {
                return r;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ 参照

    /** テスト用：出した敵の状態の説明 */
    public static String describeMobs(Run run) {
        StringBuilder sb = new StringBuilder("refs=" + run.mobRefs.size());
        ServerLevel arena = run.mobRefs.isEmpty() ? null
                : (ServerLevel) run.mobRefs.values().iterator().next().level();
        for (Map.Entry<UUID, Entity> e : run.mobRefs.entrySet()) {
            Entity en = e.getValue();
            sb.append(" [").append(en.getType().toShortString()).append(" removed=").append(en.getRemovalReason())
                    .append(" alive=").append(en.isAlive()).append(" hp=")
                    .append(en instanceof net.minecraft.world.entity.LivingEntity le ? le.getHealth() : -1)
                    .append(" lookup=").append(arena == null ? "?" : String.valueOf(arena.getEntity(e.getKey()) != null))
                    .append(" dead=").append(run.deadMobs.contains(e.getKey())).append("]");
        }
        return sb.toString();
    }

    /**
     * 出した敵の「今の」エンティティ。チャンクの読み込み直しで別のオブジェクトに
     * 入れ替わっていたら、探し直して覚え直す。見つからなければ null。
     */
    @Nullable
    private static Entity resolve(ServerLevel arena, Run run, UUID id) {
        Entity ref = run.mobRefs.get(id);
        if (ref != null && !ref.isRemoved()) {
            return ref;
        }
        Entity now = arena.getEntity(id);
        if (now != null) {
            run.mobRefs.put(id, now);
        }
        return now;
    }

    /** 挑戦中に出した敵のうち、まだ生きているもの */
    public static List<Entity> aliveMobs(Run run) {
        List<Entity> list = new ArrayList<>();
        ServerLevel arena = run.mobRefs.isEmpty() ? null
                : (ServerLevel) run.mobRefs.values().iterator().next().level();
        if (arena == null) {
            return list;
        }
        for (UUID id : new ArrayList<>(run.mobRefs.keySet())) {
            Entity e = resolve(arena, run, id);
            if (e != null && e.isAlive()) {
                list.add(e);
            }
        }
        return list;
    }

    @Nullable
    public static Run runOf(UUID player) {
        return BY_PLAYER.get(player);
    }

    public static boolean isInRun(UUID player) {
        return BY_PLAYER.containsKey(player);
    }

    public static List<Room> rooms() {
        ensureRooms();
        return ROOMS;
    }

    public static ServerLevel arena(MinecraftServer server) {
        return server.getLevel(PDDimensions.ARENA);
    }

    private static void ensureRooms() {
        int want = PDConfig.ROOM_COUNT.get();
        while (ROOMS.size() < want) {
            ROOMS.add(new Room(ROOMS.size()));
        }
    }

    public static int activeCount(String dungeonId) {
        int n = 0;
        for (Room r : rooms()) {
            if (r.run != null && r.run.def.id.equals(dungeonId)) {
                n++;
            }
        }
        return n;
    }

    public static int freeRooms() {
        int n = 0;
        int max = PDConfig.ROOM_COUNT.get();
        for (Room r : rooms()) {
            if (r.index < max && r.isFree()) {
                n++;
            }
        }
        return n;
    }

    // ------------------------------------------------------------------ 開始

    public static void start(MinecraftServer server, ServerPlayer leader, DungeonDef stored) {
        start(server, leader, stored, com.chigusa.partydungeon.data.Difficulty.NORMAL);
    }

    public static void start(MinecraftServer server, ServerPlayer leader, DungeonDef stored,
            com.chigusa.partydungeon.data.Difficulty difficulty) {
        start(server, leader, stored, difficulty, false);
    }

    public static void start(MinecraftServer server, ServerPlayer leader, DungeonDef stored,
            com.chigusa.partydungeon.data.Difficulty difficulty, boolean test) {
        if (!PartyManager.canLead(leader.getUUID())) {
            Msg.warn(leader, "ダンジョンを選べるのはパーティのリーダーだけです。");
            return;
        }
        if (!stored.published) {
            Msg.warn(leader, "このダンジョンはまだ公開されていません。");
            return;
        }
        PDData data = PDData.get(server);
        List<ServerPlayer> members = PartyManager.onlineMembers(server, leader);
        for (ServerPlayer p : members) {
            if (isInRun(p.getUUID())) {
                Msg.warn(leader, p.getName().getString() + " さんは、もうダンジョンに入っています。");
                return;
            }
        }
        if (!test) {
            for (ServerPlayer p : members) {
                long left = data.cooldownLeft(p.getUUID(), stored.id);
                if (left > 0) {
                    Msg.warn(leader, p.getName().getString() + " さんは、このダンジョンにあと "
                            + Msg.formatWait(left) + " 挑めません（再挑戦の待ち時間）。");
                    return;
                }
            }
        }
        Room room = findRoom(stored);
        if (room == null) {
            int pos = queuePos(leader.getUUID());
            if (pos == 0) {
                cancelQueue(leader.getUUID());
                QUEUE.add(new Waiting(leader.getUUID(), stored.id, difficulty, test));
                pos = QUEUE.size();
            }
            for (ServerPlayer p : members) {
                Msg.info(p, "部屋が満員なので、順番待ちに並びました（" + pos + " 番目）。空いたら自動で始まります。");
            }
            return;
        }
        cancelQueue(leader.getUUID());
        DungeonTemplate tpl = DungeonTemplate.load(server, stored.id);
        if (tpl == null) {
            Msg.warn(leader, "ダンジョンの設計図が見つかりません。作った人に、もう一度公開（/pd publish）してもらってください。");
            return;
        }
        ServerLevel arena = arena(server);
        if (arena == null) {
            Msg.warn(leader, "挑戦用のディメンションが読み込めません。");
            return;
        }

        Run run = new Run(stored.copy(), difficulty, tpl, room);
        run.test = test;
        room.run = run;
        for (ServerPlayer p : members) {
            run.members.add(p.getUUID());
            run.roster.add(p.getUUID());
            BY_PLAYER.put(p.getUUID(), run);
            Msg.info(p, "「" + stored.name + "」の部屋 " + (room.index + 1) + " 番を準備しています…");
        }
        data.dirtyRooms.put(room.index, new int[] {tpl.sizeX, tpl.sizeY, tpl.sizeZ});
        data.setDirty();

        final Room fRoom = room;
        BlockJobs.add(BlockJobs.place(arena, room.origin, tpl, () -> begin(server, run, fRoom)));
    }

    private static void begin(MinecraftServer server, Run run, Room room) {
        ServerLevel arena = arena(server);
        // 前回の残りの敵やアイテムを消す
        discardEntities(arena, run.box());

        PDData data = PDData.get(server);
        List<ServerPlayer> online = new ArrayList<>();
        for (UUID id : run.members) {
            ServerPlayer p = server.getPlayerList().getPlayer(id);
            if (p != null) {
                online.add(p);
            }
        }
        if (online.isEmpty()) {
            finish(server, run, false);
            return;
        }
        BlockPos start = run.world(run.def.start);
        for (ServerPlayer p : online) {
            data.returns.put(p.getUUID(), ReturnInfo.of(p));
            p.teleportTo(arena, start.getX() + 0.5, start.getY(), start.getZ() + 0.5, p.getYRot(), 0);
            p.setGameMode(GameType.ADVENTURE);
            Msg.ok(p, "「" + run.def.name + "」【" + run.difficulty.label + "】開始！ クリア条件: " + run.def.clear.label);
            DungeonMusic.field(p, run.def);
        }
        data.setDirty();
        run.state = State.ACTIVE;
        run.startTick = server.getTickCount();
        findDoors(run);
        setDoors(arena, run, true);
        for (SpawnState s : run.spawns) {
            if (s.point.triggerRadius() <= 0) {
                spawn(arena, run, s);
            }
        }
        PartyDungeon.LOGGER.info("[Party Dungeon] 部屋{} 「{}」開始 {}人", room.index + 1, run.def.name, online.size());
    }

    // ------------------------------------------------------------------ ボス部屋の扉・宝箱

    private static void findDoors(Run run) {
        run.doors.clear();
        net.minecraft.world.level.block.Block door = com.chigusa.partydungeon.registry.PDRegistry.BOSS_DOOR.get();
        java.util.Set<Integer> ids = new java.util.HashSet<>();
        for (int i = 0; i < run.tpl.palette.size(); i++) if (run.tpl.palette.get(i).is(door)) ids.add(i);
        if (ids.isEmpty()) return;
        for (int i = 0; i < run.tpl.data.length; i++) if (ids.contains(run.tpl.data[i])) run.doors.add(run.tpl.relPos(i));
    }

    private static void setDoors(ServerLevel arena, Run run, boolean open) {
        net.minecraft.world.level.block.Block door = com.chigusa.partydungeon.registry.PDRegistry.BOSS_DOOR.get();
        for (BlockPos rel : run.doors) {
            BlockPos at = run.world(rel);
            net.minecraft.world.level.block.state.BlockState st = arena.getBlockState(at);
            if (st.is(door) && st.getValue(com.chigusa.partydungeon.block.BossDoorBlock.OPEN) != open)
                arena.setBlock(at, st.setValue(com.chigusa.partydungeon.block.BossDoorBlock.OPEN, open), 3);
        }
        if (!run.doors.isEmpty())
            arena.playSound(null, run.world(run.doors.get(0)), open ? SoundEvents.IRON_DOOR_OPEN : SoundEvents.IRON_DOOR_CLOSE, SoundSource.BLOCKS, 1f, 0.6f);
    }

    /** 難易度ごとの宝箱の中身（バニラの宝箱の中身を使う） */
    private static net.minecraft.resources.ResourceKey<net.minecraft.world.level.storage.loot.LootTable> chestTable(com.chigusa.partydungeon.data.Difficulty d) {
        return switch (d) {
            case EASY -> net.minecraft.world.level.storage.loot.BuiltInLootTables.SIMPLE_DUNGEON;
            case NORMAL -> net.minecraft.world.level.storage.loot.BuiltInLootTables.ABANDONED_MINESHAFT;
            case HARD -> net.minecraft.world.level.storage.loot.BuiltInLootTables.DESERT_PYRAMID;
            case VERY_HARD -> net.minecraft.world.level.storage.loot.BuiltInLootTables.STRONGHOLD_CORRIDOR;
            case CHAOS -> net.minecraft.world.level.storage.loot.BuiltInLootTables.BASTION_TREASURE;
        };
    }

    /** 宝箱を開ける（攻略中のときだけ。1人ずつ別の中身）。開けたら true */
    public static boolean openChest(ServerPlayer p, BlockPos pos) {
        Run run = BY_PLAYER.get(p.getUUID());
        if (run == null || run.state == State.PREPARING || !run.box().contains(pos.getCenter())) return false;
        String key = p.getUUID() + "|" + pos.asLong();
        net.minecraft.world.SimpleContainer box = run.chests.computeIfAbsent(key, k -> {
            net.minecraft.world.SimpleContainer c = new net.minecraft.world.SimpleContainer(27);
            ServerLevel level = p.serverLevel();
            var table = p.server.reloadableRegistries().getLootTable(chestTable(run.difficulty));
            var params = new net.minecraft.world.level.storage.loot.LootParams.Builder(level)
                    .withParameter(net.minecraft.world.level.storage.loot.parameters.LootContextParams.ORIGIN, pos.getCenter())
                    .withParameter(net.minecraft.world.level.storage.loot.parameters.LootContextParams.THIS_ENTITY, p)
                    .withLuck(p.getLuck())
                    .create(net.minecraft.world.level.storage.loot.parameters.LootContextParamSets.CHEST);
            table.fill(c, params, p.getRandom().nextLong());
            return c;
        });
        p.openMenu(new net.minecraft.world.SimpleMenuProvider((id, inv, pl) -> net.minecraft.world.inventory.ChestMenu.threeRows(id, inv, box),
                net.minecraft.network.chat.Component.literal("宝箱【" + run.difficulty.label + "】")));
        p.serverLevel().playSound(null, pos, SoundEvents.CHEST_OPEN, SoundSource.BLOCKS, 0.8f, 1.0f);
        return true;
    }

    // ------------------------------------------------------------------ 毎tick

    public static void tick(MinecraftServer server) {
        BlockJobs.tick();
        if (++tickCounter % 10 != 0) {
            return;
        }
        tickQueue(server);
        ServerLevel arena = arena(server);
        if (arena == null) {
            return;
        }
        long now = server.getTickCount();
        for (Room room : rooms()) {
            Run run = room.run;
            if (run == null) {
                continue;
            }
            if (run.state == State.ACTIVE) {
                tickActive(server, arena, run, now);
            } else if (run.state == State.CLEARED && now >= run.returnTick) {
                finish(server, run, true);
            } else if (run.state == State.CLEARED) {
                int left = (int) Math.ceil((run.returnTick - now) / 20.0);
                if (left != run.lastCountdown) {
                    run.lastCountdown = left;
                    for (ServerPlayer p : onlineMembers(server, run)) {
                        p.displayClientMessage(net.minecraft.network.chat.Component.literal("★ クリア！ あと " + left + " 秒で帰還")
                                .withStyle(left <= 5 ? net.minecraft.ChatFormatting.RED : net.minecraft.ChatFormatting.GOLD), true);
                        if (left <= 5) p.playNotifySound(SoundEvents.NOTE_BLOCK_HAT.value(), SoundSource.MASTER, 0.8f, 1.5f);
                    }
                }
            }
        }
    }

    private static void tickActive(MinecraftServer server, ServerLevel arena, Run run, long now) {
        List<ServerPlayer> online = onlineMembers(server, run);
        if (online.isEmpty()) {
            finish(server, run, false);
            return;
        }
        if (now % 5 == 0) guardMobs(arena, run);
        // 近づいたら出る敵
        for (SpawnState s : run.spawns) {
            if (s.triggered) {
                continue;
            }
            BlockPos at = run.world(s.point.rel());
            double r2 = (double) s.point.triggerRadius() * s.point.triggerRadius();
            for (ServerPlayer p : online) {
                if (p.level() == arena && p.blockPosition().distSqr(at) <= r2) {
                    spawn(arena, run, s);
                    break;
                }
            }
        }
        if (!run.doorsClosed && !run.doors.isEmpty()) {
            for (SpawnState s : run.spawns) {
                if (s.point.boss() && s.triggered && s.point.triggerRadius() > 0) {
                    // ボスに近づいた人（いちばん近い人）のそばへ、外にいる仲間を引き寄せてから閉める
                    BlockPos boss = run.world(s.point.rel());
                    double r2 = (double) s.point.triggerRadius() * s.point.triggerRadius();
                    ServerPlayer leader = null;
                    double best = Double.MAX_VALUE;
                    for (ServerPlayer p : online) {
                        if (p.level() != arena) continue;
                        double d = p.blockPosition().distSqr(boss);
                        if (d < best) {
                            best = d;
                            leader = p;
                        }
                    }
                    if (leader != null) {
                        for (ServerPlayer p : online) {
                            if (p == leader || p.isSpectator()) continue;
                            if (p.level() == arena && p.blockPosition().distSqr(boss) <= r2) continue;
                            p.teleportTo(arena, leader.getX(), leader.getY(), leader.getZ(), leader.getYRot(), leader.getXRot());
                            p.fallDistance = 0;
                            Msg.info(p, "ボス部屋へ引き寄せられた！");
                        }
                    }
                    setDoors(arena, run, false);
                    run.doorsClosed = true;
                    for (ServerPlayer p : online) {
                        Msg.warn(p, "扉が閉まった！ ボスを倒すまで出られない！");
                        p.playNotifySound(SoundEvents.IRON_DOOR_CLOSE, SoundSource.MASTER, 1f, 0.6f);
                    }
                    break;
                }
            }
        }
        if (isCleared(arena, run, online)) {
            PartyDungeon.LOGGER.info("[Party Dungeon] 部屋{} 「{}」クリア", run.room.index + 1, run.def.name);
            run.state = State.CLEARED;
            run.clearTick = now;
            int delay = PDConfig.RETURN_DELAY_SECONDS.get();
            if (run.def.clear == ClearCondition.BOSS) delay = Math.max(delay, 15);
            setDoors(arena, run, true);
            run.returnTick = now + delay * 20L;
            String time = Msg.formatTime(now - run.startTick);
            int rank = run.test ? 0 : recordRanking(server, run, now - run.startTick);
            boolean first = true;
            for (ServerPlayer p : online) {
                // jsn-Craft の依頼・スマホのお知らせ（入っていれば）
                com.chigusa.partydungeon.api.PDApi.cleared(p, run.def, run.difficulty.id, run.difficulty.label, first);
                first = false;
                Msg.ok(p, "★ クリア！【" + run.difficulty.label + "】タイム " + time + "  " + delay + " 秒後に元の場所へ戻ります。落ちているアイテムや宝箱は今のうちに！");
                p.connection.send(new net.minecraft.network.protocol.game.ClientboundSetTitlesAnimationPacket(5, 40, 10));
                p.connection.send(new net.minecraft.network.protocol.game.ClientboundSetTitleTextPacket(
                        net.minecraft.network.chat.Component.literal("★ クエストクリア！").withStyle(net.minecraft.ChatFormatting.GOLD, net.minecraft.ChatFormatting.BOLD)));
                p.connection.send(new net.minecraft.network.protocol.game.ClientboundSetSubtitleTextPacket(
                        net.minecraft.network.chat.Component.literal("あと " + delay + " 秒で帰還").withStyle(net.minecraft.ChatFormatting.YELLOW)));
                if (rank > 0) {
                    Msg.ok(p, "ランキング " + rank + " 位に入りました！【" + run.difficulty.label + "】");
                }
                rollRewards(server, run, p);
                p.playNotifySound(SoundEvents.UI_TOAST_CHALLENGE_COMPLETE, SoundSource.MASTER, 1f, 1f);
            }
            // 残っている敵は片付ける
            for (Entity e : aliveMobs(run)) {
                e.discard();
            }
        }
    }

    private static boolean isCleared(ServerLevel arena, Run run, List<ServerPlayer> online) {
        ClearCondition c = run.def.clear;
        if (c == ClearCondition.GOAL) {
            if (run.def.goal == null) {
                return false;
            }
            BlockPos goal = run.world(run.def.goal);
            double r2 = (double) run.def.goalRadius * run.def.goalRadius + 0.5;
            for (ServerPlayer p : online) {
                if (p.level() == arena && p.blockPosition().distSqr(goal) <= r2) {
                    return true;
                }
            }
            return false;
        }
        boolean any = false;
        for (SpawnState s : run.spawns) {
            if (c == ClearCondition.BOSS && !s.point.boss()) {
                continue;
            }
            any = true;
            if (!s.triggered) {
                return false;
            }
            for (UUID id : s.mobs) {
                if (!isDead(arena, run, id)) {
                    return false;
                }
            }
        }
        return any;
    }

    /**
     * 倒されたかどうか。
     * 出した直後や、少し離れてチャンクが一時的に読み込まれていないときは、
     * UUID で探しても見つからないことがあるため、出したときのエンティティを覚えておいて
     * 「消えた理由」で判断する。
     */
    private static boolean isDead(ServerLevel arena, Run run, UUID id) {
        if (run.deadMobs.contains(id)) {
            return true;
        }
        Entity ref = run.mobRefs.get(id);
        if (ref != null && !ref.isRemoved()) {
            return !ref.isAlive();
        }
        if (ref != null) {
            Entity.RemovalReason why = ref.getRemovalReason();
            if (why != null && why.shouldDestroy()) {
                // 倒された、または消された
                return true;
            }
            if (why == Entity.RemovalReason.CHANGED_DIMENSION) {
                // ポータルなどで部屋の外へ出てしまった
                return true;
            }
        }
        // チャンクの読み込み直しで別のオブジェクトになっている：探し直す
        Entity now = arena.getEntity(id);
        if (now != null) {
            run.mobRefs.put(id, now);
            return !now.isAlive();
        }
        // 見つからないだけなら、まだ生きているとみなす
        return false;
    }

    private static void spawn(ServerLevel arena, Run run, SpawnState s) {
        s.triggered = true;
        if (s.point.boss() && !run.bossMusic) {
            run.bossMusic = true;
            DungeonMusic.boss(arena.getServer(), run, s.point.entity());
        }
        EntityType<?> type = BuiltInRegistries.ENTITY_TYPE.getOptional(s.point.entity()).orElse(null);
        if (type == null) {
            PartyDungeon.LOGGER.warn("[Party Dungeon] モブが見つかりません（MODが外された？）: {}", s.point.entity());
            return;
        }
        BlockPos at = run.world(s.point.rel());
        int count = run.difficulty.scaleCount(s.point.count());
        for (int i = 0; i < count; i++) {
            Entity e;
            try {
                e = type.spawn(arena, at, MobSpawnType.EVENT);
            } catch (Exception ex) {
                PartyDungeon.LOGGER.warn("[Party Dungeon] モブを出せません: {}", s.point.entity(), ex);
                continue;
            }
            if (e == null) {
                PartyDungeon.LOGGER.warn("[Party Dungeon] モブを出せませんでした: {} at {}", s.point.entity(), at);
                continue;
            }
            if (e instanceof Mob mob) {
                mob.setPersistenceRequired();
                applyDifficulty(mob, run.difficulty);
            }
            s.mobs.add(e.getUUID());
            run.mobRefs.put(e.getUUID(), e);
            BY_MOB.put(e.getUUID(), run);
        }
    }

    // ------------------------------------------------------------------ 敵が壁に埋まる・外に出るのを防ぐ

    /** 敵の体がブロックにめり込んでいるか（ワープするボスが壁の中に出たとき） */
    private static boolean stuck(ServerLevel arena, Entity e, net.minecraft.world.phys.Vec3 at) {
        AABB bb = e.getBoundingBox().move(at.subtract(e.position())).deflate(0.15);
        return !arena.noCollision(e, bb);
    }

    /** ダンジョンの中（壁の内側）か */
    private static boolean inside(Run run, net.minecraft.world.phys.Vec3 at) {
        return run.box().deflate(0.5).contains(at);
    }

    /** 埋まった・外に出た敵を、最後にいた安全な場所（なければ出てきた場所）に戻す */
    private static void guardMobs(ServerLevel arena, Run run) {
        for (SpawnState s : run.spawns) {
            for (UUID id : s.mobs) {
                Entity e = run.mobRefs.get(id);
                if (e == null || e.isRemoved() || e.level() != arena) continue;
                net.minecraft.world.phys.Vec3 pos = e.position();
                if (inside(run, pos) && !stuck(arena, e, pos)) {
                    run.safePos.put(id, pos);
                    continue;
                }
                net.minecraft.world.phys.Vec3 back = run.safePos.get(id);
                if (back == null || stuck(arena, e, back)) back = net.minecraft.world.phys.Vec3.atBottomCenterOf(run.world(s.point.rel()));
                e.teleportTo(back.x, back.y, back.z);
                e.setDeltaMovement(net.minecraft.world.phys.Vec3.ZERO);
            }
        }
    }

    /** ワープ（エンダーマンのような瞬間移動）の行き先が、壁の中やダンジョンの外ならやめさせる */
    public static boolean blockTeleport(Entity e, net.minecraft.world.phys.Vec3 to) {
        Run run = BY_MOB.get(e.getUUID());
        if (run == null || !(e.level() instanceof ServerLevel arena)) return false;
        return !inside(run, to) || stuck(arena, e, to);
    }

    /**
     * ダンジョンの敵（とその矢・魔法・爆発など）がプレイヤーに当てたダメージに、難易度の倍率をかける。
     * 殴る攻撃だけでなく、どんな攻撃でも同じ強さになるように。
     */
    public static float scaleDamage(Entity attacker, float amount) {
        if (attacker == null) return amount;
        Run run = BY_MOB.get(attacker.getUUID());
        return run == null ? amount : (float) (amount * run.difficulty.damage);
    }

    /**
     * 難易度の固定ダメージ：守り（防具・軽減・吸収ハート）に関係なく、ダンジョンの敵の攻撃に最後に足す。
     * イージー 0 / ノーマル 1 / ハード 3 / ベリーハード 5 / カオス 10（1 = ハート半分）
     */
    public static float fixedDamage(Entity attacker) {
        if (attacker == null) return 0;
        Run run = BY_MOB.get(attacker.getUUID());
        if (run == null) return 0;
        return switch (run.difficulty) {
            case EASY -> 0;
            case NORMAL -> 1;
            case HARD -> 3;
            case VERY_HARD -> 5;
            case CHAOS -> 10;
        };
    }

    /** ダンジョンの敵は、壁に埋まっても息苦しさのダメージを受けない（すぐ戻すので） */
    public static boolean isDungeonMob(Entity e) {
        return BY_MOB.containsKey(e.getUUID());
    }

    // ------------------------------------------------------------------ 難易度と報酬

    private static final ResourceLocation MOD_HEALTH = ResourceLocation.fromNamespaceAndPath(PartyDungeon.MOD_ID, "difficulty_health");
    private static final ResourceLocation MOD_DAMAGE = ResourceLocation.fromNamespaceAndPath(PartyDungeon.MOD_ID, "difficulty_damage");
    private static final ResourceLocation MOD_SPEED = ResourceLocation.fromNamespaceAndPath(PartyDungeon.MOD_ID, "difficulty_speed");

    /** 難易度に合わせて、体力・攻撃力・速さを変える */
    static void applyDifficulty(Mob mob, com.chigusa.partydungeon.data.Difficulty d) {
        addMultiplier(mob, Attributes.MAX_HEALTH, MOD_HEALTH, d.health - 1.0);
        // 攻撃力は「殴る」にしか効かないので使わない。かわりに当たったときに倍率をかける（矢・魔法・爆発もそろう）→ scaleDamage
        AttributeInstance atk = mob.getAttribute(Attributes.ATTACK_DAMAGE);
        if (atk != null) atk.removeModifier(MOD_DAMAGE);
        addMultiplier(mob, Attributes.MOVEMENT_SPEED, MOD_SPEED, d.speed);
        mob.setHealth(mob.getMaxHealth());
    }

    private static void addMultiplier(Mob mob, net.minecraft.core.Holder<net.minecraft.world.entity.ai.attributes.Attribute> attr,
            ResourceLocation id, double amount) {
        if (Math.abs(amount) < 1e-6) {
            return;
        }
        AttributeInstance inst = mob.getAttribute(attr);
        if (inst == null) {
            return;
        }
        inst.removeModifier(id);
        inst.addPermanentModifier(new AttributeModifier(id, amount, AttributeModifier.Operation.ADD_MULTIPLIED_TOTAL));
    }

    /** クリアしたとき、その人が受け取る報酬をくじ引きで決める */
    private static void rollRewards(MinecraftServer server, Run run, ServerPlayer p) {
        List<com.chigusa.partydungeon.data.Reward> table = run.def.rewards.get(run.difficulty);
        if (table == null || table.isEmpty()) {
            return;
        }
        List<net.minecraft.world.item.ItemStack> got = new ArrayList<>();
        for (com.chigusa.partydungeon.data.Reward r : table) {
            if (p.getRandom().nextInt(100) < r.chance()) {
                net.minecraft.world.item.ItemStack st = r.stack(server.registryAccess());
                if (!st.isEmpty()) {
                    got.add(st);
                }
            }
        }
        run.pendingRewards.put(p.getUUID(), got);
        if (got.isEmpty()) {
            Msg.info(p, "今回は報酬なし…");
        } else {
            StringBuilder sb = new StringBuilder("報酬: ");
            for (int i = 0; i < got.size(); i++) {
                if (i > 0) {
                    sb.append("、");
                }
                sb.append(got.get(i).getHoverName().getString()).append(" ×").append(got.get(i).getCount());
            }
            Msg.ok(p, sb + "（戻ったときに渡します）");
        }
    }

    private static void giveRewards(Run run, ServerPlayer p) {
        List<net.minecraft.world.item.ItemStack> got = run.pendingRewards.remove(p.getUUID());
        if (got == null) {
            return;
        }
        for (net.minecraft.world.item.ItemStack st : got) {
            if (!p.getInventory().add(st.copy())) {
                p.drop(st.copy(), false);
            }
        }
    }

    // ------------------------------------------------------------------ 終了

    /** 挑戦を終わらせて、全員を戻し、部屋を片付ける */
    public static void finish(MinecraftServer server, Run run, boolean cleared) {
        if (!run.test && run.state != State.PREPARING) {
            int minutes = PDConfig.RETRY_COOLDOWN_MINUTES.get();
            if (minutes > 0) {
                long until = System.currentTimeMillis() + minutes * 60_000L;
                for (UUID id : run.roster) {
                    PDData.get(server).setCooldown(id, run.def.id, until);
                }
            }
        }
        PartyDungeon.LOGGER.info("[Party Dungeon] 部屋{} 「{}」終了（{}）", run.room.index + 1, run.def.name,
                cleared ? "クリア" : "中断");
        PDData data = PDData.get(server);
        for (UUID id : run.members) {
            BY_PLAYER.remove(id);
            ServerPlayer p = server.getPlayerList().getPlayer(id);
            if (p != null) {
                DungeonMusic.clear(p);
                ReturnInfo info = data.returns.remove(id);
                if (info != null) {
                    info.restore(p);
                }
                giveRewards(run, p);
                if (!cleared && run.state != State.PREPARING) {
                    Msg.info(p, "ダンジョンが終了しました。");
                }
            }
        }
        data.setDirty();
        run.members.clear();
        for (SpawnState s : run.spawns) {
            for (UUID id : s.mobs) {
                BY_MOB.remove(id);
            }
        }
        cleanRoom(server, run.room, run.tpl.sizeX, run.tpl.sizeY, run.tpl.sizeZ);
    }

    private static void cleanRoom(MinecraftServer server, Room room, int sx, int sy, int sz) {
        ServerLevel arena = arena(server);
        room.run = null;
        room.cleaning = true;
        BlockPos o = room.origin;
        discardEntities(arena, new AABB(o.getX(), o.getY(), o.getZ(), o.getX() + sx, o.getY() + sy, o.getZ() + sz));
        BlockJobs.add(BlockJobs.clear(arena, o, sx, sy, sz, () -> {
            room.cleaning = false;
            PDData d = PDData.get(server);
            d.dirtyRooms.remove(room.index);
            d.setDirty();
        }));
    }

    private static void discardEntities(ServerLevel level, AABB box) {
        for (Entity e : level.getEntities((Entity) null, box.inflate(2), e -> !(e instanceof Player))) {
            e.discard();
        }
    }

    /** 自分だけ抜ける（/pd exit） */
    public static void leave(MinecraftServer server, ServerPlayer p) {
        Run run = BY_PLAYER.remove(p.getUUID());
        if (run == null) {
            return;
        }
        run.members.remove(p.getUUID());
        DungeonMusic.clear(p);
        PDData data = PDData.get(server);
        ReturnInfo info = data.returns.remove(p.getUUID());
        data.setDirty();
        if (info != null) {
            info.restore(p);
        }
        giveRewards(run, p);
        Msg.info(p, "ダンジョンから抜けました。");
        for (ServerPlayer other : onlineMembers(server, run)) {
            Msg.info(other, p.getName().getString() + " さんがダンジョンから抜けました。");
        }
        if (run.members.isEmpty() && run.state != State.PREPARING) {
            finish(server, run, false);
        }
    }

    private static List<ServerPlayer> onlineMembers(MinecraftServer server, Run run) {
        List<ServerPlayer> list = new ArrayList<>();
        for (UUID id : run.members) {
            ServerPlayer p = server.getPlayerList().getPlayer(id);
            if (p != null) {
                list.add(p);
            }
        }
        return list;
    }

    // ------------------------------------------------------------------ イベントから呼ばれる

    public static void onMobDeath(Entity entity) {
        Run run = BY_MOB.remove(entity.getUUID());
        if (run != null) {
            run.deadMobs.add(entity.getUUID());
        }
    }

    /** ダンジョン内で死んだ：持ち物を預かる（落とさない） */
    /**
     * ダンジョン内で死んだ：その人は挑戦から抜け、復活すると元の場所に戻る。
     * 持ち物は残る（カオスは設定により全ロス）。
     */
    public static void onPlayerDeath(ServerPlayer p) {
        Run run = BY_PLAYER.get(p.getUUID());
        if (run == null) {
            return;
        }
        MinecraftServer server = p.server;
        boolean lose = run.difficulty == com.chigusa.partydungeon.data.Difficulty.CHAOS
                && PDConfig.CHAOS_LOSES_ITEMS.get();
        if (lose) {
            // 全ロス：何も落とさず消える（買い戻しの祭壇で、お金を払えば取り戻せる）。追加の装備枠（Curios）も同じ
            Buyback.storeExtra(p, CuriosKeep.takeAll(p).values());
            Buyback.store(p);
            p.getInventory().clearContent();
            p.experienceLevel = 0;
            p.totalExperience = 0;
            p.experienceProgress = 0f;
            Msg.warn(p, "カオスで倒れたため、持ち物と経験値をすべて失いました…（持ち物は「買い戻しの祭壇」で買い戻せます）");
        } else if (PDConfig.KEEP_INVENTORY.get()) {
            SAVED_INV.put(p.getUUID(), p.getInventory().save(new net.minecraft.nbt.ListTag()));
            Map<String, net.minecraft.world.item.ItemStack> curios = CuriosKeep.takeAll(p);   // 追加の装備枠も預かる
            if (!curios.isEmpty()) SAVED_CURIOS.put(p.getUUID(), curios);
            SAVED_XP.put(p.getUUID(), new int[] {p.experienceLevel, p.totalExperience});
            SAVED_XP_PROGRESS.put(p.getUUID(), p.experienceProgress);
            p.getInventory().clearContent();
        }
        // 挑戦から外す（戻り先は残しておき、復活したときに戻す）
        BY_PLAYER.remove(p.getUUID());
        run.members.remove(p.getUUID());
        run.pendingRewards.remove(p.getUUID());
        for (ServerPlayer other : onlineMembers(server, run)) {
            Msg.info(other, p.getName().getString() + " さんが倒れました。（残り " + run.members.size() + " 人）");
        }
        if (run.members.isEmpty() && run.state != State.PREPARING) {
            Msg.info(p, "全員が倒れたので、ダンジョンは終了です。");
            finish(server, run, false);
        }
    }

    /** 死んだときに預かった追加の装備枠（Curios）。復活したら返す */
    private static final Map<UUID, Map<String, net.minecraft.world.item.ItemStack>> SAVED_CURIOS = new HashMap<>();

    /** 復活したら、預かった追加の装備枠を返す（Curios 自身の引き継ぎが終わったあとに） */
    public static void restoreCurios(ServerPlayer p) {
        Map<String, net.minecraft.world.item.ItemStack> c = SAVED_CURIOS.remove(p.getUUID());
        if (c != null) CuriosKeep.restore(p, c);
    }

    public static boolean keepsExperience(UUID id) {
        return SAVED_XP.containsKey(id);
    }

    /** 復活した新しいプレイヤーに持ち物を返す */
    public static void onPlayerClone(ServerPlayer newPlayer) {
        net.minecraft.nbt.ListTag inv = SAVED_INV.remove(newPlayer.getUUID());
        if (inv != null) {
            newPlayer.getInventory().load(inv);
        }
        int[] xp = SAVED_XP.remove(newPlayer.getUUID());
        Float progress = SAVED_XP_PROGRESS.remove(newPlayer.getUUID());
        if (xp != null) {
            newPlayer.experienceLevel = xp[0];
            newPlayer.totalExperience = xp[1];
            newPlayer.experienceProgress = progress == null ? 0f : progress;
        }
    }

    /** 復活したらスタート地点へ */
    /** 復活したら元の場所（現世）へ */
    public static void onRespawn(MinecraftServer server, ServerPlayer p) {
        if (isInRun(p.getUUID())) {
            return;
        }
        PDData data = PDData.get(server);
        ReturnInfo info = data.returns.remove(p.getUUID());
        if (info == null) {
            return;
        }
        data.setDirty();
        info.restore(p);
        Msg.info(p, "ダンジョンで倒れたので、元の場所に戻りました。");
    }

    /** クリアの記録をランキングに入れる。順位（入らなければ 0） */
    private static int recordRanking(MinecraftServer server, Run run, long ticks) {
        List<UUID> ids = new ArrayList<>();
        List<String> names = new ArrayList<>();
        for (UUID id : run.roster) {
            if (ids.size() >= com.chigusa.partydungeon.data.RankEntry.MAX_MEMBERS) {
                break;
            }
            ids.add(id);
            names.add(PartyManager.nameOf(server, id));
        }
        return PDData.get(server).record(run.def.id, run.difficulty.id,
                new com.chigusa.partydungeon.data.RankEntry(ticks, ids, names, System.currentTimeMillis()));
    }

    public static void onLogout(MinecraftServer server, ServerPlayer p) {
        cancelQueue(p.getUUID());
        Run run = BY_PLAYER.remove(p.getUUID());
        if (run == null) {
            return;
        }
        run.members.remove(p.getUUID());
        // 戻り先は残しておき、次にログインしたときに戻す
        if (run.members.isEmpty() && run.state != State.PREPARING) {
            finish(server, run, false);
        }
    }

    /** ログインしたとき、挑戦中でないのに挑戦用の世界にいたら元の場所へ戻す */
    public static void onLogin(MinecraftServer server, ServerPlayer p) {
        if (p.level().dimension() != PDDimensions.ARENA || isInRun(p.getUUID())) {
            return;
        }
        PDData data = PDData.get(server);
        ReturnInfo info = data.returns.remove(p.getUUID());
        data.setDirty();
        if (info != null) {
            info.restore(p);
        } else {
            ServerLevel ow = server.overworld();
            BlockPos spawn = ow.getSharedSpawnPos();
            p.teleportTo(ow, spawn.getX() + 0.5, spawn.getY(), spawn.getZ() + 0.5, 0, 0);
            p.setGameMode(server.getDefaultGameType());
        }
        Msg.info(p, "ダンジョンが終わっていたので、元の場所に戻しました。");
    }

    /** サーバー起動時：前回ブロックが残ったままの部屋を片付ける */
    public static void onServerStarted(MinecraftServer server) {
        reset();
        PDData data = PDData.get(server);
        for (Map.Entry<Integer, int[]> e : new HashMap<>(data.dirtyRooms).entrySet()) {
            int idx = e.getKey();
            int[] sz = e.getValue();
            if (sz.length < 3) {
                data.dirtyRooms.remove(idx);
                continue;
            }
            ensureRooms();
            while (ROOMS.size() <= idx) {
                ROOMS.add(new Room(ROOMS.size()));
            }
            cleanRoom(server, ROOMS.get(idx), sz[0], sz[1], sz[2]);
        }
    }

    public static void reset() {
        ROOMS.clear();
        QUEUE.clear();
        BY_PLAYER.clear();
        BY_MOB.clear();
        SAVED_INV.clear();
        SAVED_XP.clear();
        SAVED_XP_PROGRESS.clear();
        BlockJobs.clearAll();
    }

    private RunManager() {
    }
}
