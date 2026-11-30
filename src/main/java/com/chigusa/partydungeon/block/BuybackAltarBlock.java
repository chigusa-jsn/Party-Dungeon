package com.chigusa.partydungeon.block;

import com.chigusa.partydungeon.run.Buyback;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;

/** 買い戻しの祭壇：カオスでなくした持ち物を、お金で買い戻す（なくした本人の物だけ出る） */
public class BuybackAltarBlock extends Block {
    public BuybackAltarBlock(Properties p) {
        super(p);
    }

    @Override
    protected InteractionResult useWithoutItem(BlockState state, Level level, BlockPos pos, Player player, BlockHitResult hit) {
        if (player instanceof ServerPlayer sp) Buyback.open(sp);
        return InteractionResult.sidedSuccess(level.isClientSide);
    }
}
