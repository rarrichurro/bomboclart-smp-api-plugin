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

	/** Validates and queues a message from the site. Returns immediately. */
	ChatResult sendChat(String nickname, String message);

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
