package com.pondeplu.smpapi;

import java.nio.file.Path;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.loader.api.FabricLoader;

import com.pondeplu.smpapi.feed.EventBus;
import com.pondeplu.smpapi.game.GameBridge;

/**
 * Entry point.
 *
 * <p>Everything interesting lives in {@link GameBridge} (game side) and
 * {@link com.pondeplu.smpapi.http.ApiServer} (network side); this class just wires them together
 * and exposes the bridge to the two mixins.
 */
public final class SmpApiMod implements ModInitializer {
	public static final String MOD_ID = "smpapi";
	public static final Logger LOGGER = LoggerFactory.getLogger("smpapi");

	private static volatile GameBridge bridge;

	/** The live bridge, or {@code null} before initialisation. Mixins must null-check. */
	public static GameBridge bridge() {
		return bridge;
	}

	@Override
	public void onInitialize() {
		Path configFile = FabricLoader.getInstance().getConfigDir().resolve(MOD_ID + ".json");
		SmpApiConfig config = SmpApiConfig.load(configFile);

		if (!config.enabled) {
			LOGGER.info("[smpapi] Disabled in {} — not starting the API", configFile);
			return;
		}

		EventBus bus = new EventBus(config.historySize);
		GameBridge gameBridge = new GameBridge(config, bus, version(MOD_ID), version("minecraft"));

		bridge = gameBridge;
		gameBridge.register();

		LOGGER.info("[smpapi] Ready — will listen on {}:{} (token {})",
				config.bindAddress, config.port, config.tokenHint());
	}

	private static String version(String modId) {
		return FabricLoader.getInstance()
				.getModContainer(modId)
				.map(container -> container.getMetadata().getVersion().getFriendlyString())
				.orElse("unknown");
	}
}
