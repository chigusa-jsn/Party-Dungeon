package com.chigusa.partydungeon.run;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.neoforged.fml.ModList;
import net.neoforged.neoforge.items.IItemHandlerModifiable;

import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Curios（追加の装備枠）の中身を、死んだときに預かる・返す。Curios がなければ何もしない。
 * ダンジョンでは持ち物は預かって返しているが、Curios の枠はそのままだとダンジョンの中に落ちて消えてしまうため。
 */
public final class CuriosKeep {
    private static Method getInv, getCurios, getStacks, getCosmetic;
    private static boolean tried;

    private static boolean ready() {
        if (!tried) {
            tried = true;
            if (!ModList.get().isLoaded("curios")) return false;
            try {
                getInv = Class.forName("top.theillusivec4.curios.api.CuriosApi").getMethod("getCuriosInventory", LivingEntity.class);
                getCurios = Class.forName("top.theillusivec4.curios.api.type.capability.ICuriosItemHandler").getMethod("getCurios");
                Class<?> sh = Class.forName("top.theillusivec4.curios.api.type.inventory.ICurioStacksHandler");
                getStacks = sh.getMethod("getStacks");
                getCosmetic = sh.getMethod("getCosmeticStacks");
            } catch (Throwable t) {
                getInv = null;
            }
        }
        return getInv != null;
    }

    /** 枠の名前 → (ふつう, 見た目用) の入れ物 */
    @SuppressWarnings("unchecked")
    private static Map<String, IItemHandlerModifiable[]> handlers(ServerPlayer p) {
        Map<String, IItemHandlerModifiable[]> out = new LinkedHashMap<>();
        if (!ready()) return out;
        try {
            Optional<?> inv = (Optional<?>) getInv.invoke(null, p);
            if (inv.isEmpty()) return out;
            Map<String, ?> curios = (Map<String, ?>) getCurios.invoke(inv.get());
            for (Map.Entry<String, ?> e : curios.entrySet()) {
                out.put(e.getKey(), new IItemHandlerModifiable[]{(IItemHandlerModifiable) getStacks.invoke(e.getValue()),
                        (IItemHandlerModifiable) getCosmetic.invoke(e.getValue())});
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /** 全部取り出して返す（枠は空にする）。キー = 枠の名前:番号:見た目用か */
    public static Map<String, ItemStack> takeAll(ServerPlayer p) {
        Map<String, ItemStack> out = new LinkedHashMap<>();
        for (Map.Entry<String, IItemHandlerModifiable[]> e : handlers(p).entrySet()) {
            for (int k = 0; k < 2; k++) {
                IItemHandlerModifiable h = e.getValue()[k];
                if (h == null) continue;
                for (int i = 0; i < h.getSlots(); i++) {
                    ItemStack s = h.getStackInSlot(i);
                    if (s.isEmpty()) continue;
                    out.put(e.getKey() + ":" + i + ":" + k, s.copy());
                    h.setStackInSlot(i, ItemStack.EMPTY);
                }
            }
        }
        return out;
    }

    /** 元の枠に戻す（枠がなくなっていたり、ふさがっていたら持ち物へ。入らなければ足元に） */
    public static void restore(ServerPlayer p, Map<String, ItemStack> saved) {
        Map<String, IItemHandlerModifiable[]> hs = handlers(p);
        for (Map.Entry<String, ItemStack> e : saved.entrySet()) {
            String[] k = e.getKey().split(":");
            boolean done = false;
            try {
                IItemHandlerModifiable[] pair = hs.get(k[0]);
                int slot = Integer.parseInt(k[1]), which = Integer.parseInt(k[2]);
                if (pair != null && pair[which] != null && slot < pair[which].getSlots() && pair[which].getStackInSlot(slot).isEmpty()) {
                    pair[which].setStackInSlot(slot, e.getValue());
                    done = true;
                }
            } catch (Exception ignored) {
            }
            if (!done && !p.getInventory().add(e.getValue())) p.drop(e.getValue(), false);
        }
    }

    private CuriosKeep() {}
}
