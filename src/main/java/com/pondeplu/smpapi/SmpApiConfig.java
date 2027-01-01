package com.pondeplu.smpapi;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

/**
 * Mod configuration, stored as {@code config/smpapi.json}.
 *
 * <p>The file is created with a freshly generated access token on first launch. The token is the
 * only thing standing between the internet and your chat, so it is never logged in full.
 */
public final class SmpApiConfig {
	private static final Gson GSON = new GsonBuilder()
			.setPrettyPrinting()
			.disableHtmlEscaping()
			.create();

	/** Set to false to keep the mod installed but the socket closed. */
	public boolean enabled = true;

	/**
	 * Address to bind to. Inside a container this has to be {@code 0.0.0.0}, otherwise nothing
	 * outside the container can reach it. Use {@code 127.0.0.1} for a bare-metal server where the
	 * website runs on the same host.
	 */
	public String bindAddress = "0.0.0.0";

	public int port = 8765;

	/** Bearer token required by every endpoint except {@code /v1/health}. Generated if blank. */
	public String token = "";

	/**
	 * Origins allowed to call the API straight from a browser. Empty (the default) sends no CORS
	 * headers at all, which is what you want: the token belongs on your web server, not in a
	 * browser. Use {@code ["*"]} only for local experimentation.
	 */
	public List<String> allowedOrigins = new ArrayList<>();

	/** How many past events are kept in memory for replay on (re)connect. */
	public int historySize = 200;

	/** Hard cap on simultaneous API connections (streaming and one-shot alike). */
	public int maxConnections = 32;

	/**
	 * Include the raw Minecraft text component (colours, hover text) next to the plain string, so
	 * the site can render death and advancement messages with their vanilla styling.
	 */
	public boolean includeComponentJson = true;

	/** Seconds between WebSocket pings. Also used as the SSE keep-alive interval. */
	public int keepAliveSeconds = 25;

	public Chat chat = new Chat();
	public Events events = new Events();

	public static final class Chat {
		/** Allow the site to push chat messages into the game. */
		public boolean enabled = true;

		/**
		 * How a site message is rendered in game. {@code &} colour codes are translated;
		 * {@code %nickname%} and {@code %message%} are replaced with the sanitised values.
		 */
		public String format = "&9[Web] &7<&b%nickname%&7> &r%message%";

		/** The same, for messages sent with {@code "source": "discord"}. */
		public String discordFormat = "&6[&9Discord&6] &r<%nickname%> %message%";

		public int maxNicknameLength = 24;
		public int maxMessageLength = 256;

		/** Chat messages accepted per connection per minute. 0 disables the limit. */
		public int rateLimitPerMinute = 30;
	}

	public static final class Events {
		public boolean join = true;
		public boolean leave = true;
		public boolean death = true;
		public boolean advancement = true;
		/** Relay in-game chat to the site feed, so the site can show a full conversation. */
		public boolean chat = true;
	}

	// ---------------------------------------------------------------------------------------

	public static SmpApiConfig load(Path file) {
		SmpApiConfig config = new SmpApiConfig();
		boolean dirty = false;

		if (Files.isRegularFile(file)) {
			try {
				String raw = Files.readString(file, StandardCharsets.UTF_8);
				SmpApiConfig parsed = GSON.fromJson(raw, SmpApiConfig.class);

				if (parsed != null) {
					config = parsed;
				} else {
					SmpApiMod.LOGGER.warn("[smpapi] {} is empty, using defaults", file);
					dirty = true;
				}
			} catch (Exception e) {
				SmpApiMod.LOGGER.error("[smpapi] Could not read {}, falling back to defaults", file, e);

				SmpApiConfig fallback = new SmpApiConfig();
				fallback.token = generateToken();
				// Deliberately not saved: the existing file is broken, not ours to overwrite.
				SmpApiMod.LOGGER.warn("[smpapi] Using a temporary token for this run: fix {} and restart", file);
				return fallback.sanitised();
			}
		} else {
			dirty = true;
		}

		if (config.chat == null) config.chat = new Chat();
		if (config.events == null) config.events = new Events();
		if (config.allowedOrigins == null) config.allowedOrigins = new ArrayList<>();

		if (config.token == null || config.token.isBlank()) {
			config.token = generateToken();
			dirty = true;
			SmpApiMod.LOGGER.info("[smpapi] Generated a new API token in {}", file);
		}

		config.sanitised();

		if (dirty) {
			config.save(file);
		}

		return config;
	}

	public void save(Path file) {
		try {
			Path parent = file.getParent();

			if (parent != null) {
				Files.createDirectories(parent);
			}

			Files.writeString(file, GSON.toJson(this) + System.lineSeparator(), StandardCharsets.UTF_8);
		} catch (IOException e) {
			SmpApiMod.LOGGER.error("[smpapi] Could not write {}", file, e);
		}
	}

	/** Clamps everything into a range the rest of the mod can rely on. */
	public SmpApiConfig sanitised() {
		if (bindAddress == null || bindAddress.isBlank()) bindAddress = "0.0.0.0";
		port = clamp(port, 1, 65535);
		historySize = clamp(historySize, 0, 1000);
		maxConnections = clamp(maxConnections, 1, 512);
		keepAliveSeconds = clamp(keepAliveSeconds, 5, 600);

		if (chat.format == null || chat.format.isBlank()) {
			chat.format = new Chat().format;
		}

		if (chat.discordFormat == null || chat.discordFormat.isBlank()) {
			chat.discordFormat = new Chat().discordFormat;
		}

		chat.maxNicknameLength = clamp(chat.maxNicknameLength, 1, 64);
		chat.maxMessageLength = clamp(chat.maxMessageLength, 1, 1024);
		chat.rateLimitPerMinute = clamp(chat.rateLimitPerMinute, 0, 6000);

		return this;
	}

	/** A redacted form safe to print in the server log. */
	public String tokenHint() {
		if (token == null || token.length() < 8) {
			return "(too short)";
		}

		return token.substring(0, 4) + "…" + token.substring(token.length() - 4);
	}

	private static String generateToken() {
		byte[] bytes = new byte[32];
		new SecureRandom().nextBytes(bytes);
		return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
	}

	private static int clamp(int value, int min, int max) {
		return Math.max(min, Math.min(max, value));
	}
}
