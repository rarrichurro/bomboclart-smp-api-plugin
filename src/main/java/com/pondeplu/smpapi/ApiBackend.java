package com.pondeplu.smpapi;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

/**
 * Everything the HTTP layer is allowed to ask of the game.
 *
 * <p>Keeping it to three calls means the socket threads never touch Minecraft internals directly:
 * the implementation answers from snapshots it maintains on the server thread, and chat is handed
 * back to the server thread before it is broadcast.
 */
public interface ApiBackend {
	/** Server name, version, uptime, player counts. */
	JsonObject status();

	/** One object per online player. */
	JsonArray players();

	/** Online count, max and the list — the part of the server list that actually moves. */
	JsonObject playersSnapshot();

	/**
	 * The server-list ping a Minecraft client would see — MOTD, version, player counts and the
	 * server icon — so a website does not need a third-party status service to render it.
	 */
	JsonObject serverList();

	/** Validates and queues a message from outside the game. Returns immediately. */
	ChatResult sendChat(ChatSource source, String nickname, String message);

	/**
	 * The mods this server actually loaded.
	 *
	 * @param includeNested  include jar-in-jar libraries shipped inside other mods
	 * @param includeBuiltin include pseudo-mods such as {@code minecraft} and {@code java}
	 */
	JsonArray mods(boolean includeNested, boolean includeBuiltin);

	/** A mod's own icon, read out of its jar, or {@code null} if it has none. */
	ModIcon modIcon(String modId);

	/** Raw image bytes plus the MIME type to serve them as. */
	record ModIcon(byte[] bytes, String contentType) {
	}

	/** Where a message came from, which decides how it looks in game and what the feed calls it. */
	enum ChatSource {
		WEB("web_chat"),
		DISCORD("discord_chat");

		public final String eventType;

		ChatSource(String eventType) {
			this.eventType = eventType;
		}

		/** The site by default, or {@code null} for a source that does not exist. */
		public static ChatSource of(String name) {
			if (name == null) {
				return WEB;
			}

			return switch (name) {
				case "web" -> WEB;
				case "discord" -> DISCORD;
				default -> null;
			};
		}
	}

	/** Outcome of a chat attempt; {@code code} is a stable machine-readable string. */
	record ChatResult(boolean ok, String code, String message) {
		private static final ChatResult ACCEPTED = new ChatResult(true, null, null);

		public static ChatResult accepted() {
			return ACCEPTED;
		}

		public static ChatResult error(String code, String message) {
			return new ChatResult(false, code, message);
		}
	}
}
