package com.chigusa.partydungeon.run;

import com.chigusa.partydungeon.PartyDungeon;
import com.chigusa.partydungeon.data.PDData;
import com.chigusa.partydungeon.menu.ButtonMenu;
import com.chigusa.partydungeon.util.Msg;
import net.minecraft.ChatFormatting;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.neoforged.fml.ModList;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * カオスでなくした持ち物の買い戻し。祭壇を右クリックすると、自分がなくした物の一覧が出て、1つずつお金で買い戻せる。
 * お金は jsn-Craft が入っていればそのお金（チップの枚数＝鉄コイン）、なければエメラルド（1個＝10）。
 */
public final class Buyback {
    private static final int MAX_STACKS = 200;

    /** 死んだときの持ち物を全部預ける（前になくした物にたす） */
    public static void store(ServerPlayer p) {
        PDData data = PDData.get(p.server);
        List<ItemStack> list = data.lost.computeIfAbsent(p.getUUID(), k -> new ArrayList<>());
        var inv = p.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack st = inv.getItem(i);
            if (!st.isEmpty()) list.add(st.copy());
        }
        while (list.size() > MAX_STACKS) list.remove(0);
        data.setDirty();
    }

    /** ほかの場所（追加の装備枠など）の物も預ける */
    public static void storeExtra(ServerPlayer p, java.util.Collection<ItemStack> items) {
        if (items.isEmpty()) return;
        PDData data = PDData.get(p.server);
        List<ItemStack> list = data.lost.computeIfAbsent(p.getUUID(), k -> new ArrayList<>());
        for (ItemStack st : items) if (!st.isEmpty()) list.add(st.copy());
        while (list.size() > MAX_STACKS) list.remove(0);
        data.setDirty();
    }

    /** 値段（チップの枚数）：珍しさ・エンチャント・個数で決まる */
    public static long price(ItemStack st) {
        long base = switch (st.getRarity()) {
            case COMMON -> 2;
            case UNCOMMON -> 15;
            case RARE -> 40;
            case EPIC -> 100;
        };
        if (st.isDamageableItem()) base += 20;
        ItemEnchantments ench = st.getOrDefault(DataComponents.ENCHANTMENTS, ItemEnchantments.EMPTY);
        int levels = 0;
        for (var e : ench.entrySet()) levels += e.getIntValue();
        base += levels * 10L;
        long count = st.getMaxStackSize() > 1 ? Math.max(1, (st.getCount() + 7) / 8) : 1;
        long total = base * count;
        // jsn-Craft がないときはエメラルド単位（10）に切り上げ
        if (!craftLoaded()) total = (total + 9) / 10 * 10;
        return Math.max(1, total);
    }

    public static void open(ServerPlayer p) {
        List<ItemStack> list = PDData.get(p.server).lost.getOrDefault(p.getUUID(), List.of());
        if (list.isEmpty()) {
            Msg.info(p, "買い戻せる持ち物はありません。");
            return;
        }
        int shown = Math.min(54, list.size());
        ButtonMenu.Builder b = new ButtonMenu.Builder(Component.literal("買い戻しの祭壇（" + list.size() + "）"), (shown + 8) / 9).kind("buyback");
        for (int i = 0; i < shown; i++) {
            ItemStack st = list.get(i);
            ItemStack icon = st.copy();
            long price = price(st);
            List<Component> lore = new ArrayList<>(icon.getOrDefault(DataComponents.LORE, ItemLore.EMPTY).lines());
            lore.add(Component.literal("買い戻す：" + priceText(price)).withStyle(s -> s.withColor(ChatFormatting.GOLD).withItalic(false)));
            lore.add(Component.literal("クリックで買い戻す").withStyle(s -> s.withColor(ChatFormatting.GRAY).withItalic(false)));
            icon.set(DataComponents.LORE, new ItemLore(lore));
            final ItemStack target = st;
            b.button(i, icon, sp -> buy(sp, target));
        }
        b.open(p);
    }

    private static void buy(ServerPlayer p, ItemStack target) {
        PDData data = PDData.get(p.server);
        List<ItemStack> list = data.lost.get(p.getUUID());
        if (list == null || !list.remove(target)) {
            open(p);
            return;
        }
        long price = price(target);
        if (!pay(p, price)) {
            list.add(0, target);
            Msg.warn(p, "お金が足りません（" + priceText(price) + "）");
            return;
        }
        if (list.isEmpty()) data.lost.remove(p.getUUID());
        data.setDirty();
        ItemStack give = target.copy();
        if (!p.getInventory().add(give)) p.drop(give, false);
        p.level().playSound(null, p.blockPosition(), SoundEvents.EXPERIENCE_ORB_PICKUP, SoundSource.PLAYERS, 0.8f, 1.2f);
        Msg.ok(p, target.getHoverName().getString() + " を買い戻しました。");
        open(p);
    }

    // ---------------- お金（jsn-Craft があればそちら） ----------------

    private static Method payHook, hasLightman;
    private static boolean tried;

    private static boolean craftLoaded() {
        init();
        return payHook != null;
    }

    private static synchronized void init() {
        if (tried) return;
        tried = true;
        if (!ModList.get().isLoaded("jsn_craft")) return;
        try {
            Class<?> c = Class.forName("com.chigusa.jsncraft.casino.Money");
            payHook = c.getMethod("pay", ServerPlayer.class, long.class);
            hasLightman = c.getMethod("hasLightman");
        } catch (Throwable t) {
            PartyDungeon.LOGGER.warn("[Party Dungeon] jsn-Craft のお金とつながらなかった: {}", t.toString());
        }
    }

    private static String priceText(long chips) {
        init();
        try {
            if (hasLightman != null && (boolean) hasLightman.invoke(null)) return "鉄コイン " + chips + " 枚分";
        } catch (Throwable ignored) {
        }
        return "エメラルド " + Math.max(1, chips / 10) + " 個";
    }

    private static boolean pay(ServerPlayer p, long chips) {
        init();
        if (payHook != null) {
            try {
                return (boolean) payHook.invoke(null, p, chips);
            } catch (Throwable t) {
                PartyDungeon.LOGGER.warn("[Party Dungeon] 支払いに失敗: {}", t.toString());
            }
        }
        int need = (int) Math.max(1, chips / 10);
        var inv = p.getInventory();
        if (inv.countItem(Items.EMERALD) < need) return false;
        for (int i = 0; i < inv.getContainerSize() && need > 0; i++) {
            ItemStack s = inv.getItem(i);
            if (s.is(Items.EMERALD)) {
                int t = Math.min(need, s.getCount());
                s.shrink(t);
                need -= t;
            }
        }
        return true;
    }

    private Buyback() {}
}
