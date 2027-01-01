package com.pondeplu.smpapi.game;

import java.io.IOException;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.serialization.JsonOps;

import net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.advancements.AdvancementType;
import net.minecraft.advancements.DisplayInfo;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentSerialization;
import net.minecraft.network.protocol.status.ServerStatus;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;

import com.pondeplu.smpapi.ApiBackend;
import com.pondeplu.smpapi.SmpApiConfig;
import com.pondeplu.smpapi.SmpApiMod;
import com.pondeplu.smpapi.feed.EventBus;
import com.pondeplu.smpapi.http.ApiServer;

/**
 * The game side of the mod: turns Minecraft events into feed entries and site messages into chat.
 *
 * <p>Everything the HTTP threads can ask for is answered from data this class keeps up to date on
 * the server thread ({@link #online}, {@link #maxPlayers}), so no socket thread ever walks a live
 * Minecraft data structure. The one call that goes the other way — chat — is handed back to the
 * server thread with {@link MinecraftServer#execute}.
 */
public final class GameBridge implements ApiBackend {
	/** Matches a legacy colour code written with {@code &}, e.g. {@code &c}. */
	private static final Pattern AMPERSAND_CODE = Pattern.compile("&([0-9a-fk-orA-FK-OR])");
	private static final Pattern PLACEHOLDER = Pattern.compile("%(nickname|message)%");
	/** Formatting codes in already-rendered text, stripped for the plain-text field. */
	private static final Pattern SECTION_CODE = Pattern.compile("§[0-9a-fk-orA-FK-OR]");

	private final SmpApiConfig config;
	private final EventBus bus;
	/** A second stream carrying only the online-player list, so status clients see nothing else. */
	private final EventBus playersBus = new EventBus(1);
	private final ApiServer apiServer;
	private final ModCatalog modCatalog = new ModCatalog();
	private final String modVersion;
	private final String minecraftVersion;

	/** Online players, maintained on the server thread, read by API threads. */
	private final Map<UUID, JsonObject> online = new ConcurrentHashMap<>();

	private volatile MinecraftServer server;
	private volatile int maxPlayers;
	private volatile long startedAtMillis;

	public GameBridge(SmpApiConfig config, EventBus bus, String modVersion, String minecraftVersion) {
		this.config = config;
		this.bus = bus;
		this.modVersion = modVersion;
		this.minecraftVersion = minecraftVersion;
		this.apiServer = new ApiServer(config, bus, playersBus, this, modVersion, minecraftVersion);
	}

	public EventBus bus() {
		return bus;
	}

	// -- lifecycle --------------------------------------------------------------------------

	public void register() {
		ServerLifecycleEvents.SERVER_STARTED.register(this::onServerStarted);
		ServerLifecycleEvents.SERVER_STOPPING.register(this::onServerStopping);

		if (config.events.join) {
			ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> onJoin(handler.player));
		}

		if (config.events.leave) {
			// Not ServerPlayConnectionEvents.DISCONNECT, which a player without a network connection,
			// such as a Carpet bot, never fires. They would stay online here forever.
			ServerPlayerEvents.LEAVE.register(this::onLeave);
		}

		if (config.events.chat) {
			ServerMessageEvents.CHAT_MESSAGE.register((message, sender, params) ->
					onChat(sender, message.signedContent()));
		}

		// Deaths and advancements arrive through the two mixins, which call back into this class.
	}

	private void onServerStarted(MinecraftServer server) {
		this.server = server;
		this.maxPlayers = server.getPlayerList().getMaxPlayers();
		this.startedAtMillis = System.currentTimeMillis();

		try {
			apiServer.start();
		} catch (IOException e) {
			SmpApiMod.LOGGER.error("[smpapi] Could not bind {}:{} — the API is not available",
					config.bindAddress, config.port, e);
			return;
		}

		JsonObject payload = new JsonObject();
		payload.addProperty("minecraft", minecraftVersion);
		payload.addProperty("mod", modVersion);
		bus.publish("server_started", payload);
		publishPlayers();
	}

	private void onServerStopping(MinecraftServer server) {
		bus.publish("server_stopping", new JsonObject());

		apiServer.stop();
		online.clear();
		this.server = null;
	}

	// -- game events ------------------------------------------------------------------------

	private void onJoin(ServerPlayer player) {
		online.put(player.getUUID(), playerJson(player));

		JsonObject payload = new JsonObject();
		payload.add("player", playerJson(player));
		addText(payload, Component.translatable("multiplayer.player.joined", player.getDisplayName()));
		payload.addProperty("online", online.size());
		bus.publish("player_join", payload);
		publishPlayers();
	}

	private void onLeave(ServerPlayer player) {
		online.remove(player.getUUID());

		JsonObject payload = new JsonObject();
		payload.add("player", playerJson(player));
		addText(payload, Component.translatable("multiplayer.player.left", player.getDisplayName()));
		payload.addProperty("online", online.size());
		bus.publish("player_leave", payload);
		publishPlayers();
	}

	private void onChat(ServerPlayer player, String message) {
		JsonObject payload = new JsonObject();
		payload.add("player", playerJson(player));
		payload.addProperty("message", message);
		addText(payload, Component.translatable("chat.type.text", player.getDisplayName(), message));
		bus.publish("player_chat", payload);
	}

	/** Called from {@code ServerPlayerMixin}. */
	public void onPlayerDeath(ServerPlayer player, DamageSource source) {
		if (!config.events.death) {
			return;
		}

		try {
			JsonObject payload = new JsonObject();
			payload.add("player", playerJson(player));
			addText(payload, player.getCombatTracker().getDeathMessage());
			payload.addProperty("damageType", source.getMsgId());

			Entity attacker = source.getEntity();

			if (attacker != null) {
				JsonObject killer = new JsonObject();
				killer.addProperty("name", attacker.getName().getString());

				if (attacker instanceof ServerPlayer killerPlayer) {
					killer.addProperty("uuid", killerPlayer.getUUID().toString());
					killer.addProperty("isPlayer", true);
				} else {
					killer.addProperty("isPlayer", false);
				}

				payload.add("killer", killer);
			}

			bus.publish("player_death", payload);
		} catch (Exception e) {
			// A feed is never worth crashing a death for.
			SmpApiMod.LOGGER.error("[smpapi] Failed to publish a death event", e);
		}
	}

	/** Called from {@code AdvancementTypeMixin} once the game decides to announce an advancement. */
	public void onAdvancement(ServerPlayer player, AdvancementHolder entry, AdvancementType frame,
			Component announcement) {
		if (!config.events.advancement) {
			return;
		}

		try {
			JsonObject advancement = new JsonObject();
			advancement.addProperty("id", entry.id().toString());
			advancement.addProperty("frame", frameName(frame));

			Optional<DisplayInfo> display = entry.value().display();

			if (display.isPresent()) {
				advancement.addProperty("title", display.get().title().getString());
				advancement.addProperty("description", display.get().description().getString());
			}

			JsonObject payload = new JsonObject();
			payload.add("player", playerJson(player));
			payload.add("advancement", advancement);
			addText(payload, announcement);
			bus.publish("player_advancement", payload);
		} catch (Exception e) {
			SmpApiMod.LOGGER.error("[smpapi] Failed to publish an advancement event", e);
		}
	}

	private static String frameName(AdvancementType frame) {
		if (frame == AdvancementType.CHALLENGE) {
			return "challenge";
		}

		if (frame == AdvancementType.GOAL) {
			return "goal";
		}

		return "task";
	}

	// -- ApiBackend -------------------------------------------------------------------------

	@Override
	public JsonObject status() {
		MinecraftServer current = server;

		JsonObject status = new JsonObject();
		status.addProperty("ok", true);
		status.addProperty("online", current != null);
		status.addProperty("minecraft", minecraftVersion);
		status.addProperty("mod", modVersion);
		status.addProperty("protocol", ApiServer.PROTOCOL_VERSION);
		status.addProperty("sessionId", bus.sessionId());
		status.addProperty("seq", bus.currentSeq());
		status.addProperty("uptimeMillis", startedAtMillis == 0 ? 0 : System.currentTimeMillis() - startedAtMillis);
		status.addProperty("chatEnabled", config.chat.enabled);

		JsonObject playerInfo = new JsonObject();
		playerInfo.addProperty("online", online.size());
		playerInfo.addProperty("max", maxPlayers);
		playerInfo.add("list", players());
		status.add("players", playerInfo);

		if (current != null) {
			float mspt = current.getCurrentSmoothedTickTime();
			status.addProperty("mspt", round(mspt));
			status.addProperty("tps", round(mspt <= 0 ? 20.0f : Math.min(20.0f, 1000.0f / mspt)));
		}

		return status;
	}

	/**
	 * Pushes the online list to status clients.
	 *
	 * <p>Called straight from join and leave rather than polled: those are the only two things that
	 * change who is online, so there is nothing to poll for.
	 */
	private void publishPlayers() {
		try {
			playersBus.publish("players", playersSnapshot());
		} catch (Exception e) {
			SmpApiMod.LOGGER.error("[smpapi] Failed to publish the player list", e);
		}
	}

	/** Who is online right now. The live half of the server list. */
	public JsonObject playersSnapshot() {
		JsonObject snapshot = new JsonObject();
		snapshot.addProperty("online", online.size());
		snapshot.addProperty("max", maxPlayers);
		snapshot.add("list", players());
		return snapshot;
	}

	@Override
	public JsonObject serverList() {
		JsonObject out = new JsonObject();
		MinecraftServer current = server;

		out.addProperty("online", current != null);

		if (current == null) {
			return out;
		}

		out.addProperty("port", current.getPort());

		ServerStatus metadata = current.getStatus();

		if (metadata != null) {
			JsonObject motd = new JsonObject();
			// Raw keeps the section signs so a site can colour it; clean is ready to print.
			String raw = metadata.description().getString();
			motd.addProperty("raw", raw);
			motd.addProperty("clean", SECTION_CODE.matcher(raw).replaceAll(""));
			out.add("motd", motd);

			metadata.version().ifPresent(version -> {
				out.addProperty("version", version.name());
				out.addProperty("protocol", version.protocol());
			});

			metadata.favicon().ifPresent(favicon -> out.addProperty(
					"icon",
					"data:image/png;base64," + Base64.getEncoder().encodeToString(favicon.iconBytes())));
		}

		if (!out.has("version")) {
			out.addProperty("version", minecraftVersion);
		}

		// Deliberately only the fixed part. Who is actually online is pushed over /v1/players,
		// so this response stays cacheable and does not go stale the moment someone logs in.
		JsonObject players = new JsonObject();
		players.addProperty("max", maxPlayers);
		out.add("players", players);

		return out;
	}

	@Override
	public JsonArray players() {
		JsonArray list = new JsonArray();

		for (JsonObject player : online.values()) {
			list.add(player.deepCopy());
		}

		return list;
	}

	@Override
	public JsonArray mods(boolean includeNested, boolean includeBuiltin) {
		return modCatalog.mods(includeNested, includeBuiltin);
	}

	@Override
	public ModIcon modIcon(String modId) {
		return modCatalog.icon(modId);
	}

	@Override
	public ChatResult sendChat(ChatSource source, String nickname, String message) {
		if (source == null) {
			return ChatResult.error("bad_source", "source must be web or discord");
		}

		if (!config.chat.enabled) {
			return ChatResult.error("chat_disabled", "site chat is disabled in smpapi.json");
		}

		MinecraftServer current = server;

		if (current == null) {
			return ChatResult.error("server_unavailable", "the Minecraft server is not running");
		}

		String cleanNickname = sanitise(nickname, config.chat.maxNicknameLength);

		if (cleanNickname == null) {
			return ChatResult.error("bad_nickname",
					"nickname must be 1-" + config.chat.maxNicknameLength + " printable characters");
		}

		String cleanMessage = sanitise(message, config.chat.maxMessageLength);

		if (cleanMessage == null) {
			return ChatResult.error("bad_message",
					"message must be 1-" + config.chat.maxMessageLength + " printable characters");
		}

		String format = source == ChatSource.DISCORD ? config.chat.discordFormat : config.chat.format;
		String rendered = render(format, cleanNickname, cleanMessage);

		current.execute(() -> {
			try {
				current.getPlayerList().broadcastSystemMessage(Component.literal(rendered), false);

				JsonObject payload = new JsonObject();
				payload.addProperty("nickname", cleanNickname);
				payload.addProperty("message", cleanMessage);
				payload.addProperty("text", SECTION_CODE.matcher(rendered).replaceAll(""));
				bus.publish(source.eventType, payload);
			} catch (Exception e) {
				SmpApiMod.LOGGER.error("[smpapi] Failed to broadcast a message from outside the game", e);
			}
		});

		return ChatResult.accepted();
	}

	// -- helpers ----------------------------------------------------------------------------

	/**
	 * Drops anything that could break the chat line or forge formatting, trims, and truncates.
	 *
	 * @return the cleaned value, or {@code null} if nothing usable is left
	 */
	static String sanitise(String raw, int maxLength) {
		if (raw == null) {
			return null;
		}

		StringBuilder out = new StringBuilder(Math.min(raw.length(), maxLength));

		raw.codePoints().forEach(codePoint -> {
			if (out.length() >= maxLength) {
				return;
			}

			// No control characters (newlines included) and no section sign: a site visitor does not
			// get to colour their own text or fake a second chat line.
			if (codePoint == '§' || Character.isISOControl(codePoint)) {
				return;
			}

			out.appendCodePoint(codePoint);
		});

		String cleaned = out.toString().trim();
		return cleaned.isEmpty() ? null : cleaned;
	}

	/**
	 * Applies the configured chat format.
	 *
	 * <p>Colour codes are translated first and placeholders second, in a single pass, so a nickname
	 * containing {@code &c} or the literal text {@code %message%} cannot inject anything.
	 */
	static String render(String format, String nickname, String message) {
		String withColours = AMPERSAND_CODE.matcher(format).replaceAll("§$1");

		Matcher matcher = PLACEHOLDER.matcher(withColours);
		StringBuilder out = new StringBuilder(withColours.length() + nickname.length() + message.length());

		while (matcher.find()) {
			String replacement = matcher.group(1).equals("nickname") ? nickname : message;
			matcher.appendReplacement(out, Matcher.quoteReplacement(replacement));
		}

		matcher.appendTail(out);
		return out.toString();
	}

	private static JsonObject playerJson(ServerPlayer player) {
		JsonObject json = new JsonObject();
		json.addProperty("uuid", player.getUUID().toString());

		String name = player.getName().getString();
		json.addProperty("name", name);

		String displayName = player.getDisplayName() == null ? null : player.getDisplayName().getString();

		if (displayName != null && !displayName.equals(name)) {
			json.addProperty("displayName", displayName);
		}

		return json;
	}

	/** Adds the rendered English string plus, if configured, the raw component for styled rendering. */
	private void addText(JsonObject payload, Component text) {
		if (text == null) {
			return;
		}

		payload.addProperty("text", text.getString());

		if (!config.includeComponentJson) {
			return;
		}

		MinecraftServer current = server;

		if (current == null) {
			return;
		}

		try {
			JsonElement component = ComponentSerialization.CODEC
					.encodeStart(current.registryAccess().createSerializationContext(JsonOps.INSTANCE), text)
					.getOrThrow();
			payload.add("component", component);
		} catch (Exception e) {
			// Styled rendering is a nicety; the plain string is always there.
			SmpApiMod.LOGGER.debug("[smpapi] Could not serialise a text component", e);
		}
	}

	private static double round(double value) {
		return Math.round(value * 100.0) / 100.0;
	}
}
