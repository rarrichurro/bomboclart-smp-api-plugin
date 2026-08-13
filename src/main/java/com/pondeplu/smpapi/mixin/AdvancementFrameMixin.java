package com.pondeplu.smpapi.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.advancement.AdvancementEntry;
import net.minecraft.advancement.AdvancementFrame;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.MutableText;

import com.pondeplu.smpapi.SmpApiMod;
import com.pondeplu.smpapi.game.GameBridge;

/**
 * Advancement announcements.
 *
 * <p>Fabric API has no advancement event, and injecting into {@code PlayerAdvancementTracker} means
 * re-deriving "was this the completing criterion?" by hand. This method is the exact point where
 * vanilla builds the chat line, and {@code PlayerAdvancementTracker} is its only caller — so
 * hooking it means the feed shows precisely what chat shows, including the announce-advancements
 * game rule and the "hidden from chat" display flag.
 */
@Mixin(AdvancementFrame.class)
public class AdvancementFrameMixin {
	@Inject(method = "getChatAnnouncementText", at = @At("RETURN"))
	private void smpapi$onAnnouncement(AdvancementEntry advancement, ServerPlayerEntity player,
			CallbackInfoReturnable<MutableText> info) {
		GameBridge bridge = SmpApiMod.bridge();

		if (bridge != null) {
			bridge.onAdvancement(player, advancement, (AdvancementFrame) (Object) this, info.getReturnValue());
		}
	}
}
