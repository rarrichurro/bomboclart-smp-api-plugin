package com.pondeplu.smpapi.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.entity.damage.DamageSource;
import net.minecraft.server.network.ServerPlayerEntity;

import com.pondeplu.smpapi.SmpApiMod;
import com.pondeplu.smpapi.game.GameBridge;

/**
 * Player deaths.
 *
 * <p>{@code ServerLivingEntityEvents.AFTER_DEATH} from Fabric API is not usable here:
 * {@code ServerPlayerEntity} overrides {@code onDeath} without calling {@code super}, so the event
 * — injected into {@code LivingEntity#onDeath} — never fires for players.
 *
 * <p>HEAD, because the combat tracker still holds the death message at that point; vanilla reads it
 * from the same place a few lines later.
 */
@Mixin(ServerPlayerEntity.class)
public abstract class ServerPlayerEntityMixin {
	@Inject(method = "onDeath(Lnet/minecraft/entity/damage/DamageSource;)V", at = @At("HEAD"))
	private void smpapi$onDeath(DamageSource source, CallbackInfo info) {
		GameBridge bridge = SmpApiMod.bridge();

		if (bridge != null) {
			bridge.onPlayerDeath((ServerPlayerEntity) (Object) this, source);
		}
	}
}
