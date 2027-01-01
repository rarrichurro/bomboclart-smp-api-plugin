package com.pondeplu.smpapi.http;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonSyntaxException;

import com.pondeplu.smpapi.ApiBackend;
import com.pondeplu.smpapi.SmpApiConfig;
import com.pondeplu.smpapi.SmpApiMod;
import com.pondeplu.smpapi.feed.EventBus;
import com.pondeplu.smpapi.feed.FeedEvent;

/**
 * The mod's HTTP + WebSocket endpoint.
 *
 * <p>One port serves everything: plain JSON requests, the WebSocket feed and the SSE fallback. A
 * thread per connection is plenty here — a handful of website processes connect, not thousands of
 * players — and it keeps the code readable compared to an NIO selector loop.
 *
 * <p>Plain HTTP responses always close the connection; keep-alive buys nothing at this traffic
 * level and every extra state machine is another way to leak sockets.
 */
public final class ApiServer {
	/** Bump when the wire format changes in a way clients must notice. */
	public static final int PROTOCOL_VERSION = 1;

	private static final int REQUEST_TIMEOUT_MILLIS = 15_000;
	private static final int SHUTDOWN_DRAIN_MILLIS = 200;

	private final SmpApiConfig config;
	private final EventBus bus;
	/** Carries only the online-player list; /v1/players subscribes here instead of the feed. */
	private final EventBus playersBus;
	private final ApiBackend backend;
	private final String modVersion;
	private final String minecraftVersion;

	private final AtomicInteger connectionCount = new AtomicInteger();
	private final AtomicLong connectionIds = new AtomicLong();
	private final Map<StreamConnection, Boolean> streams = new ConcurrentHashMap<>();
	private final Map<String, RateLimiter> chatLimiters = new ConcurrentHashMap<>();

	private volatile ServerSocket serverSocket;
	private volatile boolean running;

	public ApiServer(SmpApiConfig config, EventBus bus, EventBus playersBus, ApiBackend backend,
			String modVersion, String minecraftVersion) {
		this.config = config;
		this.bus = bus;
		this.playersBus = playersBus;
		this.backend = backend;
		this.modVersion = modVersion;
		this.minecraftVersion = minecraftVersion;
	}

	public void start() throws IOException {
		if (config.token == null || config.token.isBlank()) {
			throw new IOException("no API token configured");
		}

		ServerSocket socket = new ServerSocket();
		socket.setReuseAddress(true);
		socket.bind(new InetSocketAddress(config.bindAddress, config.port), 64);

		this.serverSocket = socket;
		this.running = true;

		Thread acceptor = new Thread(this::acceptLoop, "smpapi-acceptor");
		acceptor.setDaemon(true);
		acceptor.start();
	}

	public void stop() {
		running = false;

		ServerSocket socket = serverSocket;
		serverSocket = null;

		if (socket != null) {
			try {
				socket.close();
			} catch (IOException e) {
				// Ignored.
			}
		}

		// Give the write loops a moment to flush whatever is queued — in practice the
		// server_stopping event, which is the last thing a site sees before we vanish.
		try {
			Thread.sleep(SHUTDOWN_DRAIN_MILLIS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}

		for (StreamConnection connection : new ArrayList<>(streams.keySet())) {
			connection.close();
		}

		streams.clear();
		chatLimiters.clear();
	}

	public int streamCount() {
		return streams.size();
	}

	// -- accepting --------------------------------------------------------------------------

	private void acceptLoop() {
		SmpApiMod.LOGGER.info("[smpapi] Listening on {}:{}", config.bindAddress, config.port);

		while (running) {
			ServerSocket server = serverSocket;

			if (server == null) {
				break;
			}

			Socket socket;

			try {
				socket = server.accept();
			} catch (IOException e) {
				if (running) {
					SmpApiMod.LOGGER.warn("[smpapi] accept() failed", e);
				}

				break;
			}

			if (connectionCount.get() >= config.maxConnections) {
				rejectOverloaded(socket);
				continue;
			}

			connectionCount.incrementAndGet();

			Thread worker = new Thread(() -> {
				try {
					handle(socket);
				} finally {
					connectionCount.decrementAndGet();
					closeQuietly(socket);
				}
			}, "smpapi-conn-" + connectionIds.incrementAndGet());

			worker.setDaemon(true);
			worker.start();
		}

		SmpApiMod.LOGGER.info("[smpapi] Stopped listening");
	}

	private void rejectOverloaded(Socket socket) {
		try (socket) {
			respondError(socket.getOutputStream(), null, 503, "too_many_connections",
					"connection limit of " + config.maxConnections + " reached");
		} catch (IOException e) {
			// Ignored.
		}
	}

	private void handle(Socket socket) {
		try {
			socket.setTcpNoDelay(true);
			socket.setSoTimeout(REQUEST_TIMEOUT_MILLIS);

			InputStream in = new BufferedInputStream(socket.getInputStream(), 8192);
			OutputStream out = new BufferedOutputStream(socket.getOutputStream(), 8192);

			HttpRequest request;

			try {
				request = HttpRequest.read(in);
			} catch (HttpRequest.HttpException e) {
				respondError(out, null, e.status(), "bad_request", e.getMessage());
				return;
			}

			route(socket, in, out, request);
		} catch (SocketException | java.io.EOFException e) {
			// Client hung up. Nothing worth logging.
		} catch (IOException e) {
			SmpApiMod.LOGGER.debug("[smpapi] Connection error", e);
		} catch (Exception e) {
			SmpApiMod.LOGGER.error("[smpapi] Unexpected error while handling a request", e);
		}
	}

	// -- routing ----------------------------------------------------------------------------

	private void route(Socket socket, InputStream in, OutputStream out, HttpRequest request)
			throws IOException {
		String path = request.path();
		String method = request.method();

		if ("OPTIONS".equals(method)) {
			respond(out, request, 204, null, new byte[0], null);
			return;
		}

		// Unauthenticated on purpose: container health checks should not need the token.
		if (path.equals("/v1/health")) {
			JsonObject body = new JsonObject();
			body.addProperty("ok", true);
			body.addProperty("protocol", PROTOCOL_VERSION);
			respondJson(out, request, 200, body.toString());
			return;
		}

		if (!authorized(request)) {
			respondError(out, request, 401, "unauthorized", "missing or invalid bearer token");
			return;
		}

		switch (path) {
			case "/v1/status" -> {
				if (requireMethod(out, request, "GET")) {
					respondJson(out, request, 200, backend.status().toString());
				}
			}
			case "/v1/players" -> {
				if (request.isWebSocketUpgrade()) {
					handleWebSocket(socket, in, out, request, playersBus, this::playersFrame);
				} else if (requireMethod(out, request, "GET")) {
					respondJson(out, request, 200, playersFrame());
				}
			}
			case "/v1/players/sse" -> {
				if (requireMethod(out, request, "GET")) {
					handleSse(socket, out, request, playersBus, this::playersFrame);
				}
			}
			case "/v1/events" -> {
				if (request.isWebSocketUpgrade()) {
					handleWebSocket(socket, in, out, request, bus, null);
				} else if (requireMethod(out, request, "GET")) {
					respondJson(out, request, 200, recentEventsJson(request));
				}
			}
			case "/v1/events/sse" -> {
				if (requireMethod(out, request, "GET")) {
					handleSse(socket, out, request, bus, null);
				}
			}
			case "/v1/serverlist" -> {
				// Plain HTTP on purpose: motd, icon and version change about as often as the server
				// restarts, so this is cacheable. Who is online lives on /v1/players instead.
				if (requireMethod(out, request, "GET")) {
					respond(out, request, 200, "application/json; charset=utf-8",
							serverListFrame().getBytes(StandardCharsets.UTF_8), null,
							"public, max-age=60");
				}
			}
			case "/v1/chat" -> {
				if (requireMethod(out, request, "POST")) {
					handleChat(socket, out, request);
				}
			}
			case "/v1/mods" -> {
				if (requireMethod(out, request, "GET")) {
					JsonObject body = new JsonObject();
					body.add("mods", backend.mods(
							booleanQuery(request, "nested", false),
							booleanQuery(request, "builtin", false)));
					respondJson(out, request, 200, body.toString());
				}
			}
			default -> {
				String modId = modIconId(path);

				if (modId != null) {
					if (requireMethod(out, request, "GET")) {
						handleModIcon(out, request, modId);
					}
				} else {
					respondError(out, request, 404, "not_found", "no route for " + path);
				}
			}
		}
	}

	/** {@code /v1/mods/<id>/icon} -> {@code <id>}, or null when the path is something else. */
	private static String modIconId(String path) {
		String prefix = "/v1/mods/";
		String suffix = "/icon";

		if (!path.startsWith(prefix) || !path.endsWith(suffix)) {
			return null;
		}

		String id = path.substring(prefix.length(), path.length() - suffix.length());
		return id.isEmpty() || id.contains("/") ? null : id;
	}

	private void handleModIcon(OutputStream out, HttpRequest request, String modId) throws IOException {
		ApiBackend.ModIcon icon = backend.modIcon(modId);

		if (icon == null) {
			respondError(out, request, 404, "no_icon", "no icon for mod " + modId);
			return;
		}

		// Mod icons never change while the server is up, so let the site cache them.
		respond(out, request, 200, icon.contentType(), icon.bytes(), null, "public, max-age=3600");
	}

	private static boolean booleanQuery(HttpRequest request, String name, boolean fallback) {
		String raw = request.query(name);

		if (raw == null || raw.isBlank()) {
			return fallback;
		}

		return raw.equalsIgnoreCase("true") || raw.equals("1") || raw.equalsIgnoreCase("yes");
	}

	private boolean requireMethod(OutputStream out, HttpRequest request, String expected)
			throws IOException {
		if (expected.equals(request.method())) {
			return true;
		}

		respondError(out, request, 405, "method_not_allowed", expected + " expected");
		return false;
	}

	private String recentEventsJson(HttpRequest request) {
		long since = request.queryLong("since", -1);
		int limit = clamp(request.queryInt("limit", 50), 0, config.historySize);
		List<FeedEvent> events = bus.recent(since, limit);

		StringBuilder json = new StringBuilder(256);
		json.append("{\"type\":\"events\",\"sessionId\":\"").append(bus.sessionId())
				.append("\",\"seq\":").append(bus.currentSeq())
				.append(",\"events\":[");

		for (int i = 0; i < events.size(); i++) {
			if (i > 0) {
				json.append(',');
			}

			// Already serialised at publish time; no need to parse it back.
			json.append(events.get(i).json());
		}

		return json.append("]}").toString();
	}

	// -- chat -------------------------------------------------------------------------------

	private void handleChat(Socket socket, OutputStream out, HttpRequest request) throws IOException {
		JsonObject body;

		try {
			JsonElement parsed = JsonParser.parseString(request.bodyAsString());

			if (!parsed.isJsonObject()) {
				respondError(out, request, 400, "bad_body", "expected a JSON object");
				return;
			}

			body = parsed.getAsJsonObject();
		} catch (JsonSyntaxException | IllegalStateException e) {
			respondError(out, request, 400, "bad_body", "body is not valid JSON");
			return;
		}

		if (!limiterFor(socket).tryAcquire()) {
			respondError(out, request, 429, "rate_limited",
					"more than " + config.chat.rateLimitPerMinute + " messages per minute");
			return;
		}

		ApiBackend.ChatResult result = backend.sendChat(
				ApiBackend.ChatSource.of(stringOrNull(body, "source")),
				stringOrNull(body, "nickname"),
				stringOrNull(body, "message"));

		if (result.ok()) {
			JsonObject response = new JsonObject();
			response.addProperty("ok", true);
			respondJson(out, request, 200, response.toString());
		} else {
			respondError(out, request, statusForChatError(result.code()), result.code(), result.message());
		}
	}

	private static int statusForChatError(String code) {
		return switch (code) {
			case "chat_disabled" -> 503;
			case "server_unavailable" -> 503;
			default -> 400;
		};
	}

	private RateLimiter limiterFor(Socket socket) {
		String key = socket.getInetAddress() == null
				? "unknown"
				: socket.getInetAddress().getHostAddress();

		// Cheap guard against unbounded growth from many distinct addresses.
		if (chatLimiters.size() > 256) {
			chatLimiters.clear();
		}

		return chatLimiters.computeIfAbsent(key, ignored -> new RateLimiter(config.chat.rateLimitPerMinute));
	}

	private static String stringOrNull(JsonObject object, String member) {
		JsonElement element = object.get(member);

		if (element == null || !element.isJsonPrimitive()) {
			return null;
		}

		return element.getAsString();
	}

	// -- streaming --------------------------------------------------------------------------

	private void handleWebSocket(Socket socket, InputStream in, OutputStream out, HttpRequest request,
			EventBus stream, Supplier<String> primer) throws IOException {
		String key = request.header("sec-websocket-key");
		String version = request.header("sec-websocket-version");

		if (key == null || key.isBlank() || version == null || !version.trim().equals("13")) {
			respondError(out, request, 400, "bad_upgrade",
					"expected Sec-WebSocket-Version: 13 and a Sec-WebSocket-Key");
			return;
		}

		StringBuilder head = new StringBuilder(256);
		head.append("HTTP/1.1 101 Switching Protocols\r\n")
				.append("Upgrade: websocket\r\n")
				.append("Connection: Upgrade\r\n")
				.append("Sec-WebSocket-Accept: ").append(WebSocketConnection.acceptKey(key.trim())).append("\r\n");

		// Browsers cannot set an Authorization header on a WebSocket, so the token may arrive as a
		// subprotocol: new WebSocket(url, ["bearer", token]). Echo the one we accepted.
		if (offersBearerSubprotocol(request)) {
			head.append("Sec-WebSocket-Protocol: bearer\r\n");
		}

		head.append("\r\n");
		out.write(head.toString().getBytes(StandardCharsets.US_ASCII));
		out.flush();

		String label = "ws " + remoteName(socket);
		WebSocketConnection connection = new WebSocketConnection(socket, in, out, stream,
				config.keepAliveSeconds, label, this::onWebSocketMessage, streams::remove);

		streams.put(connection, Boolean.TRUE);
		connection.sendJson(helloFrame());

		// Status streams open with the current snapshot, so a client never waits for a change.
		if (primer != null) {
			connection.sendJson(primer.get());
		}

		subscribe(connection, request, stream);
		connection.startWriter();

		SmpApiMod.LOGGER.info("[smpapi] {} connected", label);
		connection.runReadLoop();
		SmpApiMod.LOGGER.info("[smpapi] {} disconnected", label);
	}

	private void handleSse(Socket socket, OutputStream out, HttpRequest request, EventBus stream,
			Supplier<String> primer) throws IOException {
		StringBuilder head = new StringBuilder(256);
		head.append("HTTP/1.1 200 OK\r\n")
				.append("Content-Type: text/event-stream; charset=utf-8\r\n")
				.append("Cache-Control: no-store\r\n")
				.append("Connection: close\r\n")
				// Tells nginx not to buffer the stream into uselessness.
				.append("X-Accel-Buffering: no\r\n");

		appendCors(head, request);
		head.append("\r\n");

		out.write(head.toString().getBytes(StandardCharsets.US_ASCII));
		out.flush();

		// Nothing is ever read from this socket again.
		socket.setSoTimeout(0);

		String label = "sse " + remoteName(socket);
		SseConnection connection = new SseConnection(socket, out, stream, config.keepAliveSeconds,
				label, streams::remove);

		streams.put(connection, Boolean.TRUE);
		connection.sendJson(helloFrame());

		if (primer != null) {
			connection.sendJson(primer.get());
		}

		subscribe(connection, request, stream);

		SmpApiMod.LOGGER.info("[smpapi] {} connected", label);
		connection.run();
		SmpApiMod.LOGGER.info("[smpapi] {} disconnected", label);
	}

	/** Replays what the client missed, using {@code since} or {@code Last-Event-ID}. */
	private void subscribe(StreamConnection connection, HttpRequest request, EventBus stream) {
		long since = request.queryLong("since", -1);

		if (since < 0) {
			String lastEventId = request.header("last-event-id");

			if (lastEventId != null && !lastEventId.isBlank()) {
				try {
					since = Long.parseLong(lastEventId.trim());
				} catch (NumberFormatException e) {
					since = -1;
				}
			}
		}

		int backfill = clamp(request.queryInt("backfill", 0), 0, config.historySize);
		stream.subscribe(connection, since, backfill);
	}

	/** The server's identity: motd, icon, version, port. Slow-moving, so it is fetched not streamed. */
	private String serverListFrame() {
		JsonObject frame = backend.serverList();
		frame.addProperty("type", "server_list");
		frame.addProperty("time", System.currentTimeMillis());
		return frame.toString();
	}

	/** Who is online, as a frame identical to what the stream pushes on every change. */
	private String playersFrame() {
		JsonObject frame = backend.playersSnapshot();
		frame.addProperty("type", "players");
		frame.addProperty("time", System.currentTimeMillis());
		return frame.toString();
	}

	private String helloFrame() {
		JsonObject hello = new JsonObject();
		hello.addProperty("type", "hello");
		hello.addProperty("protocol", PROTOCOL_VERSION);
		// Sequence numbers restart every boot; a different sessionId means "?since" is meaningless.
		hello.addProperty("sessionId", bus.sessionId());
		hello.addProperty("seq", bus.currentSeq());
		hello.addProperty("mod", modVersion);
		hello.addProperty("minecraft", minecraftVersion);
		hello.addProperty("chatEnabled", config.chat.enabled);
		hello.addProperty("time", System.currentTimeMillis());
		return hello.toString();
	}

	private void onWebSocketMessage(WebSocketConnection connection, String text) {
		JsonObject message;

		try {
			JsonElement parsed = JsonParser.parseString(text);

			if (!parsed.isJsonObject()) {
				connection.sendJson(errorFrame(null, "bad_frame", "expected a JSON object"));
				return;
			}

			message = parsed.getAsJsonObject();
		} catch (JsonSyntaxException | IllegalStateException e) {
			connection.sendJson(errorFrame(null, "bad_frame", "frame is not valid JSON"));
			return;
		}

		String id = stringOrNull(message, "id");
		String type = stringOrNull(message, "type");

		if (type == null) {
			connection.sendJson(errorFrame(id, "bad_frame", "missing \"type\""));
			return;
		}

		switch (type) {
			case "ping" -> {
				JsonObject pong = new JsonObject();
				pong.addProperty("type", "pong");

				if (id != null) {
					pong.addProperty("id", id);
				}

				pong.addProperty("time", System.currentTimeMillis());
				connection.sendJson(pong.toString());
			}
			case "chat" -> {
				if (!limiterFor(connection.socket).tryAcquire()) {
					connection.sendJson(errorFrame(id, "rate_limited",
							"more than " + config.chat.rateLimitPerMinute + " messages per minute"));
					return;
				}

				ApiBackend.ChatResult result = backend.sendChat(
						ApiBackend.ChatSource.of(stringOrNull(message, "source")),
						stringOrNull(message, "nickname"),
						stringOrNull(message, "message"));

				if (result.ok()) {
					JsonObject ok = new JsonObject();
					ok.addProperty("type", "ok");

					if (id != null) {
						ok.addProperty("id", id);
					}

					connection.sendJson(ok.toString());
				} else {
					connection.sendJson(errorFrame(id, result.code(), result.message()));
				}
			}
			default -> connection.sendJson(errorFrame(id, "unknown_type", "unsupported type " + type));
		}
	}

	private static String errorFrame(String id, String code, String message) {
		JsonObject error = new JsonObject();
		error.addProperty("type", "error");

		if (id != null) {
			error.addProperty("id", id);
		}

		error.addProperty("code", code);
		error.addProperty("message", message);
		return error.toString();
	}

	// -- auth -------------------------------------------------------------------------------

	private boolean authorized(HttpRequest request) {
		String expected = config.token;

		if (expected == null || expected.isBlank()) {
			return false;
		}

		String provided = presentedToken(request);

		if (provided == null) {
			return false;
		}

		return MessageDigest.isEqual(
				provided.getBytes(StandardCharsets.UTF_8),
				expected.getBytes(StandardCharsets.UTF_8));
	}

	private static String presentedToken(HttpRequest request) {
		String authorization = request.header("authorization");

		if (authorization != null) {
			String trimmed = authorization.trim();

			if (trimmed.regionMatches(true, 0, "bearer ", 0, 7)) {
				String value = trimmed.substring(7).trim();

				if (!value.isEmpty()) {
					return value;
				}
			}
		}

		String query = request.query("token");

		if (query != null && !query.isBlank()) {
			return query.trim();
		}

		String protocols = request.header("sec-websocket-protocol");

		if (protocols != null) {
			String[] parts = protocols.split(",");

			for (int i = 0; i + 1 < parts.length; i++) {
				if (parts[i].trim().equalsIgnoreCase("bearer")) {
					return parts[i + 1].trim();
				}
			}
		}

		return null;
	}

	private static boolean offersBearerSubprotocol(HttpRequest request) {
		String protocols = request.header("sec-websocket-protocol");

		if (protocols == null) {
			return false;
		}

		for (String part : protocols.split(",")) {
			if (part.trim().equalsIgnoreCase("bearer")) {
				return true;
			}
		}

		return false;
	}

	// -- responses --------------------------------------------------------------------------

	private void respondJson(OutputStream out, HttpRequest request, int status, String json)
			throws IOException {
		respond(out, request, status, "application/json; charset=utf-8",
				json.getBytes(StandardCharsets.UTF_8), null);
	}

	private void respondError(OutputStream out, HttpRequest request, int status, String code,
			String message) throws IOException {
		JsonObject body = new JsonObject();
		body.addProperty("ok", false);
		body.addProperty("error", code);
		body.addProperty("message", message == null ? "" : message);

		String extra = status == 401 ? "WWW-Authenticate: Bearer\r\n" : null;
		respond(out, request, status, "application/json; charset=utf-8",
				body.toString().getBytes(StandardCharsets.UTF_8), extra);
	}

	private void respond(OutputStream out, HttpRequest request, int status, String contentType,
			byte[] body, String extraHeaders) throws IOException {
		respond(out, request, status, contentType, body, extraHeaders, "no-store");
	}

	private void respond(OutputStream out, HttpRequest request, int status, String contentType,
			byte[] body, String extraHeaders, String cacheControl) throws IOException {
		StringBuilder head = new StringBuilder(256);
		head.append("HTTP/1.1 ").append(status).append(' ').append(reason(status)).append("\r\n");

		if (contentType != null) {
			head.append("Content-Type: ").append(contentType).append("\r\n");
		}

		head.append("Content-Length: ").append(body.length).append("\r\n")
				.append("Cache-Control: ").append(cacheControl).append("\r\n")
				.append("Connection: close\r\n");

		if (extraHeaders != null) {
			head.append(extraHeaders);
		}

		appendCors(head, request);
		head.append("\r\n");

		out.write(head.toString().getBytes(StandardCharsets.US_ASCII));
		out.write(body);
		out.flush();
	}

	private void appendCors(StringBuilder head, HttpRequest request) {
		if (request == null || config.allowedOrigins == null || config.allowedOrigins.isEmpty()) {
			return;
		}

		String origin = request.header("origin");

		if (origin == null || origin.isBlank()) {
			return;
		}

		boolean wildcard = config.allowedOrigins.contains("*");

		if (!wildcard && !config.allowedOrigins.contains(origin)) {
			return;
		}

		head.append("Access-Control-Allow-Origin: ").append(wildcard ? "*" : origin).append("\r\n");

		if (!wildcard) {
			head.append("Vary: Origin\r\n");
		}

		head.append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
				.append("Access-Control-Allow-Headers: Authorization, Content-Type, Last-Event-ID\r\n")
				.append("Access-Control-Max-Age: 600\r\n");
	}

	private static String reason(int status) {
		return switch (status) {
			case 200 -> "OK";
			case 204 -> "No Content";
			case 400 -> "Bad Request";
			case 401 -> "Unauthorized";
			case 404 -> "Not Found";
			case 405 -> "Method Not Allowed";
			case 411 -> "Length Required";
			case 413 -> "Payload Too Large";
			case 429 -> "Too Many Requests";
			case 431 -> "Request Header Fields Too Large";
			case 500 -> "Internal Server Error";
			case 503 -> "Service Unavailable";
			default -> "Status";
		};
	}

	private static String remoteName(Socket socket) {
		return socket.getInetAddress() == null
				? "unknown"
				: socket.getInetAddress().getHostAddress() + ":" + socket.getPort();
	}

	private static void closeQuietly(Socket socket) {
		try {
			socket.close();
		} catch (IOException e) {
			// Ignored.
		}
	}

	private static int clamp(int value, int min, int max) {
		return Math.max(min, Math.min(max, value));
	}
}
