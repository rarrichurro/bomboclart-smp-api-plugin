package com.pondeplu.smpapi.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.advancements.AdvancementType;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.level.ServerPlayer;

import com.pondeplu.smpapi.SmpApiMod;
import com.pondeplu.smpapi.game.GameBridge;

/**
 * Advancement announcements.
 *
 * <p>Fabric API has no advancement event, and injecting into {@code PlayerAdvancements} means
 * re-deriving "was this the completing criterion?" by hand. This method is the exact point where
 * vanilla builds the chat line, and {@code PlayerAdvancements} is its only caller — so
 * hooking it means the feed shows precisely what chat shows, including the announce-advancements
 * game rule and the "hidden from chat" display flag.
 */
@Mixin(AdvancementType.class)
public class AdvancementTypeMixin {
	@Inject(method = "createAnnouncement", at = @At("RETURN"))
	private void smpapi$onAnnouncement(AdvancementHolder advancement, ServerPlayer player,
			CallbackInfoReturnable<MutableComponent> info) {
		GameBridge bridge = SmpApiMod.bridge();

		if (bridge != null) {
			bridge.onAdvancement(player, advancement, (AdvancementType) (Object) this, info.getReturnValue());
		}
	}
}
