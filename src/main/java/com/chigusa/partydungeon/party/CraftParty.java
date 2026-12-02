package com.chigusa.partydungeon.party;

import net.minecraft.server.level.ServerPlayer;
import net.neoforged.fml.ModList;

import java.lang.reflect.Method;

/**
 * jsn-Craft のパーティー（仲間の体力が見える）と、いっしょに組む・抜ける。
 * jsn-Craft がなければ何もしない。
 */
final class CraftParty {
    private static Method link, unlink;
    private static boolean tried;

    private static boolean ready() {
        if (!tried) {
            tried = true;
            if (ModList.get().isLoaded("jsn_craft")) {
                try {
                    Class<?> c = Class.forName("com.chigusa.jsncraft.party.PartyManager");
                    link = c.getMethod("link", ServerPlayer.class, ServerPlayer.class);
                    unlink = c.getMethod("unlink", ServerPlayer.class);
                } catch (Throwable ignored) {
                    link = null;
                }
            }
        }
        return link != null;
    }

    static void link(ServerPlayer leader, ServerPlayer member) {
        if (leader == null || member == null || !ready()) return;
        try {
            link.invoke(null, leader, member);
        } catch (Throwable ignored) {
        }
    }

    static void unlink(ServerPlayer player) {
        if (player == null || !ready()) return;
        try {
            unlink.invoke(null, player);
        } catch (Throwable ignored) {
        }
    }

    private CraftParty() {}
}
