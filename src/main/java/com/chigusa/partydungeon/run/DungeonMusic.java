package com.chigusa.partydungeon.run;

import com.chigusa.partydungeon.data.DungeonDef;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.fml.ModList;

import java.lang.reflect.Method;
import java.util.UUID;

/**
 * ダンジョンの曲（jsn-Music があるときだけ）。
 * 入ったら道中の曲、ボスが出たらボスの曲、出たら元のフィールドの曲に戻る。
 * ダンジョンごとに /pd music・/pd bossmusic で変えられる（空=標準の曲、none=変えない）。
 */
public final class DungeonMusic {
    public static final String DEFAULT_FIELD = "dungeon", DEFAULT_BOSS = "boss";
    private static Method force;
    private static boolean tried;

    private static void call(ServerPlayer p, String track) {
        if (!tried) {
            tried = true;
            if (ModList.get().isLoaded("jsn_music")) {
                try {
                    force = Class.forName("com.chigusa.jsnmusic.MusicNet").getMethod("force", ServerPlayer.class, String.class);
                } catch (Throwable ignored) {
                }
            }
        }
        if (force == null) return;
        try {
            force.invoke(null, p, track);
        } catch (Throwable ignored) {
        }
    }

    private static String pick(String set, String def) {
        if (set == null || set.isEmpty()) return def;
        return set.equals("none") ? null : set;
    }

    public static void field(ServerPlayer p, DungeonDef d) {
        String t = pick(d.music, DEFAULT_FIELD);
        if (t != null) call(p, t);
    }

    /**
     * ボスが出たとき。ほかのMODのボス（自分のBGMを持っていることが多い）は、標準のままなら曲を止めて、そのBGMにかぶせない。
     * /pd bossmusic で曲を決めてあれば、そちらを流す。
     */
    public static void boss(MinecraftServer server, RunManager.Run run, net.minecraft.resources.ResourceLocation bossType) {
        String set = run.def.bossMusic;
        String t;
        if ((set == null || set.isEmpty()) && bossType != null && !bossType.getNamespace().equals("minecraft")) t = "jsn_music:none";
        else t = pick(set, DEFAULT_BOSS);
        if (t == null) return;
        for (UUID id : run.members) {
            ServerPlayer p = server.getPlayerList().getPlayer(id);
            if (p != null) call(p, t);
        }
    }

    public static void clear(ServerPlayer p) {
        call(p, null);
    }

    private DungeonMusic() {}
}
