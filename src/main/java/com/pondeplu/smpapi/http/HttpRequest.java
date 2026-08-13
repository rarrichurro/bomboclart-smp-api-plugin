package com.pondeplu.smpapi.http;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * A deliberately small HTTP/1.1 request reader.
 *
 * <p>Only what this API needs: a request line, headers, and an optional {@code Content-Length}
 * body. No chunked bodies, no pipelining, no keep-alive — every plain HTTP response closes the
 * connection. Streaming endpoints take the socket over after the request is parsed, which is why
 * this reads bytes itself instead of wrapping the stream in a {@code BufferedReader} (that would
 * swallow bytes belonging to the first WebSocket frame).
 */
public final class HttpRequest {
	public static final int MAX_LINE_BYTES = 8 * 1024;
	public static final int MAX_HEADERS = 64;
	public static final int MAX_BODY_BYTES = 64 * 1024;

	private final String method;
	private final String path;
	private final String rawQuery;
	private final Map<String, String> headers;
	private final Map<String, String> query;
	private final byte[] body;

	private HttpRequest(String method, String path, String rawQuery, Map<String, String> headers, byte[] body) {
		this.method = method;
		this.path = path;
		this.rawQuery = rawQuery;
		this.headers = Collections.unmodifiableMap(headers);
		this.query = Collections.unmodifiableMap(parseQuery(rawQuery));
		this.body = body;
	}

	public String method() {
		return method;
	}

	/** Path with any trailing slash removed (except for the root). */
	public String path() {
		return path;
	}

	public String rawQuery() {
		return rawQuery;
	}

	public byte[] body() {
		return body;
	}

	public String bodyAsString() {
		return new String(body, StandardCharsets.UTF_8);
	}

	/** Header lookup; the name is case-insensitive. */
	public String header(String name) {
		return headers.get(name.toLowerCase(Locale.ROOT));
	}

	public String query(String name) {
		return query.get(name);
	}

	public long queryLong(String name, long fallback) {
		String raw = query.get(name);

		if (raw == null || raw.isBlank()) {
			return fallback;
		}

		try {
			return Long.parseLong(raw.trim());
		} catch (NumberFormatException e) {
			return fallback;
		}
	}

	public int queryInt(String name, int fallback) {
		return (int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, queryLong(name, fallback)));
	}

	public boolean isWebSocketUpgrade() {
		String upgrade = header("upgrade");
		String connection = header("connection");

		return upgrade != null
				&& upgrade.trim().equalsIgnoreCase("websocket")
				&& connection != null
				&& connection.toLowerCase(Locale.ROOT).contains("upgrade");
	}

	// ---------------------------------------------------------------------------------------

	public static HttpRequest read(InputStream in) throws IOException {
		String requestLine = readLine(in);

		if (requestLine == null) {
			throw new EOFException("connection closed before a request line arrived");
		}

		if (requestLine.isEmpty()) {
			throw new HttpException(400, "empty request line");
		}

		String[] parts = requestLine.split(" ");

		if (parts.length != 3) {
			throw new HttpException(400, "malformed request line");
		}

		String method = parts[0].toUpperCase(Locale.ROOT);
		String target = parts[1];

		String path = target;
		String rawQuery = "";
		int mark = target.indexOf('?');

		if (mark >= 0) {
			path = target.substring(0, mark);
			rawQuery = target.substring(mark + 1);
		}

		path = decode(path);

		// Strip a trailing slash so /v1/players and /v1/players/ are the same route.
		while (path.length() > 1 && path.endsWith("/")) {
			path = path.substring(0, path.length() - 1);
		}

		Map<String, String> headers = new LinkedHashMap<>();

		while (true) {
			String line = readLine(in);

			if (line == null) {
				throw new EOFException("connection closed inside the headers");
			}

			if (line.isEmpty()) {
				break;
			}

			if (headers.size() >= MAX_HEADERS) {
				throw new HttpException(431, "too many headers");
			}

			int colon = line.indexOf(':');

			if (colon <= 0) {
				throw new HttpException(400, "malformed header");
			}

			String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
			String value = line.substring(colon + 1).trim();

			// Repeated headers are joined the way RFC 9110 says they should be.
			headers.merge(name, value, (a, b) -> a + ", " + b);
		}

		byte[] body = new byte[0];
		String lengthHeader = headers.get("content-length");

		if (headers.containsKey("transfer-encoding")) {
			throw new HttpException(411, "chunked bodies are not supported, send Content-Length");
		}

		if (lengthHeader != null && !lengthHeader.isBlank()) {
			int length;

			try {
				length = Integer.parseInt(lengthHeader.trim());
			} catch (NumberFormatException e) {
				throw new HttpException(400, "bad Content-Length");
			}

			if (length < 0) {
				throw new HttpException(400, "bad Content-Length");
			}

			if (length > MAX_BODY_BYTES) {
				throw new HttpException(413, "body larger than " + MAX_BODY_BYTES + " bytes");
			}

			body = readFully(in, length);
		}

		return new HttpRequest(method, path, rawQuery, headers, body);
	}

	private static String readLine(InputStream in) throws IOException {
		ByteArrayOutputStream buffer = new ByteArrayOutputStream(128);

		while (true) {
			int b = in.read();

			if (b < 0) {
				return buffer.size() == 0 ? null : buffer.toString(StandardCharsets.ISO_8859_1);
			}

			if (b == '\n') {
				byte[] bytes = buffer.toByteArray();
				int length = bytes.length;

				if (length > 0 && bytes[length - 1] == '\r') {
					length--;
				}

				return new String(bytes, 0, length, StandardCharsets.ISO_8859_1);
			}

			if (buffer.size() >= MAX_LINE_BYTES) {
				throw new HttpException(431, "line longer than " + MAX_LINE_BYTES + " bytes");
			}

			buffer.write(b);
		}
	}

	static byte[] readFully(InputStream in, int length) throws IOException {
		byte[] out = new byte[length];
		int read = 0;

		while (read < length) {
			int n = in.read(out, read, length - read);

			if (n < 0) {
				throw new EOFException("connection closed after " + read + " of " + length + " bytes");
			}

			read += n;
		}

		return out;
	}

	private static Map<String, String> parseQuery(String rawQuery) {
		Map<String, String> out = new LinkedHashMap<>();

		if (rawQuery == null || rawQuery.isEmpty()) {
			return out;
		}

		for (String pair : rawQuery.split("&")) {
			if (pair.isEmpty()) {
				continue;
			}

			int equals = pair.indexOf('=');
			String key = equals < 0 ? pair : pair.substring(0, equals);
			String value = equals < 0 ? "" : pair.substring(equals + 1);

			out.putIfAbsent(decode(key), decode(value));
		}

		return out;
	}

	private static String decode(String value) {
		try {
			return URLDecoder.decode(value, StandardCharsets.UTF_8);
		} catch (IllegalArgumentException e) {
			return value;
		}
	}

	/** Thrown while parsing; carries the status code to answer with. */
	public static final class HttpException extends IOException {
		private final int status;

		public HttpException(int status, String message) {
			super(message);
			this.status = status;
		}

		public int status() {
			return status;
		}
	}
}
