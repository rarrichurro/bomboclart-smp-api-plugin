package com.pondeplu.smpapi.http;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.function.Consumer;

import com.pondeplu.smpapi.SmpApiMod;
import com.pondeplu.smpapi.feed.EventBus;

/**
 * A single WebSocket connection, RFC 6455 over the socket we already accepted.
 *
 * <p>Hand-rolled on purpose: Minecraft does not ship a WebSocket server, and a dependency-free mod
 * jar is one less thing to keep in sync with the server's classpath. Only what a JSON event feed
 * needs is implemented — text messages (fragmented or not), ping/pong, and a clean close. Binary
 * messages and extensions are rejected.
 */
public final class WebSocketConnection extends StreamConnection {
	/** RFC 6455 §1.3. */
	private static final String MAGIC = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

	private static final int OP_CONTINUATION = 0x0;
	private static final int OP_TEXT = 0x1;
	private static final int OP_BINARY = 0x2;
	private static final int OP_CLOSE = 0x8;
	private static final int OP_PING = 0x9;
	private static final int OP_PONG = 0xA;

	public static final int CLOSE_NORMAL = 1000;
	public static final int CLOSE_PROTOCOL_ERROR = 1002;
	public static final int CLOSE_UNSUPPORTED_DATA = 1003;
	public static final int CLOSE_TOO_BIG = 1009;
	public static final int CLOSE_INTERNAL_ERROR = 1011;

	private static final int MAX_MESSAGE_BYTES = 64 * 1024;

	@FunctionalInterface
	public interface MessageHandler {
		void onMessage(WebSocketConnection connection, String text);
	}

	private final InputStream in;
	private final MessageHandler handler;
	private final Object writeLock = new Object();
	private final int keepAliveSeconds;

	private volatile boolean closeFrameSent;
	private volatile long lastInboundMillis = System.currentTimeMillis();

	public WebSocketConnection(Socket socket, InputStream in, OutputStream out, EventBus bus,
			int keepAliveSeconds, String label, MessageHandler handler,
			Consumer<StreamConnection> onClose) {
		super(socket, out, bus, keepAliveSeconds, label, onClose);
		this.in = in;
		this.handler = handler;
		this.keepAliveSeconds = keepAliveSeconds;
	}

	/** The {@code Sec-WebSocket-Accept} value for a client's {@code Sec-WebSocket-Key}. */
	public static String acceptKey(String clientKey) {
		try {
			MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
			byte[] digest = sha1.digest((clientKey + MAGIC).getBytes(StandardCharsets.US_ASCII));
			return Base64.getEncoder().encodeToString(digest);
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-1 is required by every JVM", e);
		}
	}

	/** Starts the write loop on its own thread; the caller keeps this thread for reading. */
	public void startWriter() {
		Thread thread = new Thread(this::runWriteLoop, "smpapi-ws-writer");
		thread.setDaemon(true);
		thread.start();
	}

	// -- reading ----------------------------------------------------------------------------

	/** Blocks until the peer closes, misbehaves, or goes silent. */
	public void runReadLoop() {
		ByteArrayOutputStream assembly = new ByteArrayOutputStream();
		boolean assembling = false;

		try {
			socket.setSoTimeout(keepAliveSeconds * 1000);

			while (!isClosed()) {
				int first;

				try {
					first = in.read();
				} catch (SocketTimeoutException e) {
					// Idle is fine, silence is not: we ping on the same interval, so a peer that has
					// not said anything in three intervals is gone.
					if (System.currentTimeMillis() - lastInboundMillis > 3L * keepAliveSeconds * 1000L) {
						SmpApiMod.LOGGER.debug("[smpapi] {} stopped responding to pings", label());
						break;
					}

					continue;
				}

				if (first < 0) {
					break;
				}

				lastInboundMillis = System.currentTimeMillis();

				boolean fin = (first & 0x80) != 0;
				int reserved = first & 0x70;
				int opcode = first & 0x0F;

				if (reserved != 0) {
					closeWith(CLOSE_PROTOCOL_ERROR, "reserved bits set");
					return;
				}

				int second = in.read();

				if (second < 0) {
					break;
				}

				boolean masked = (second & 0x80) != 0;
				long length = second & 0x7F;

				if (length == 126) {
					byte[] extended = HttpRequest.readFully(in, 2);
					length = ((extended[0] & 0xFFL) << 8) | (extended[1] & 0xFFL);
				} else if (length == 127) {
					byte[] extended = HttpRequest.readFully(in, 8);
					length = 0;

					for (byte b : extended) {
						length = (length << 8) | (b & 0xFFL);
					}

					if (length < 0) {
						closeWith(CLOSE_PROTOCOL_ERROR, "negative payload length");
						return;
					}
				}

				if (!masked) {
					// Clients must mask. An unmasked frame means a broken or hostile peer.
					closeWith(CLOSE_PROTOCOL_ERROR, "client frames must be masked");
					return;
				}

				boolean control = (opcode & 0x08) != 0;

				if (control && (!fin || length > 125)) {
					closeWith(CLOSE_PROTOCOL_ERROR, "malformed control frame");
					return;
				}

				if (length > MAX_MESSAGE_BYTES || assembly.size() + length > MAX_MESSAGE_BYTES) {
					closeWith(CLOSE_TOO_BIG, "message larger than " + MAX_MESSAGE_BYTES + " bytes");
					return;
				}

				byte[] mask = HttpRequest.readFully(in, 4);
				byte[] payload = HttpRequest.readFully(in, (int) length);

				for (int i = 0; i < payload.length; i++) {
					payload[i] = (byte) (payload[i] ^ mask[i & 3]);
				}

				switch (opcode) {
					case OP_PING -> writeFrame(OP_PONG, payload);
					case OP_PONG -> {
						// lastInboundMillis was already refreshed above.
					}
					case OP_CLOSE -> {
						int code = payload.length >= 2
								? ((payload[0] & 0xFF) << 8) | (payload[1] & 0xFF)
								: CLOSE_NORMAL;
						closeWith(code == 1005 || code == 1006 ? CLOSE_NORMAL : code, null);
						return;
					}
					case OP_BINARY -> {
						closeWith(CLOSE_UNSUPPORTED_DATA, "binary frames are not supported");
						return;
					}
					case OP_TEXT -> {
						if (assembling) {
							closeWith(CLOSE_PROTOCOL_ERROR, "new message started mid-fragment");
							return;
						}

						assembly.reset();
						assembly.write(payload);
						assembling = true;

						if (fin) {
							assembling = false;
							dispatch(assembly.toByteArray());
							assembly.reset();
						}
					}
					case OP_CONTINUATION -> {
						if (!assembling) {
							closeWith(CLOSE_PROTOCOL_ERROR, "continuation without a message");
							return;
						}

						assembly.write(payload);

						if (fin) {
							assembling = false;
							dispatch(assembly.toByteArray());
							assembly.reset();
						}
					}
					default -> {
						closeWith(CLOSE_PROTOCOL_ERROR, "unknown opcode " + opcode);
						return;
					}
				}
			}
		} catch (IOException e) {
			// Normal: the peer vanished mid-frame.
		} finally {
			close();
		}
	}

	private void dispatch(byte[] utf8) {
		String text = new String(utf8, StandardCharsets.UTF_8);

		try {
			handler.onMessage(this, text);
		} catch (Exception e) {
			SmpApiMod.LOGGER.warn("[smpapi] Error handling a message from {}", label(), e);
		}
	}

	// -- writing ----------------------------------------------------------------------------

	@Override
	public void sendJson(String json) {
		enqueue(json);
	}

	@Override
	protected void writePayload(String payload) throws IOException {
		writeFrame(OP_TEXT, payload.getBytes(StandardCharsets.UTF_8));
	}

	@Override
	protected void writeKeepAlive() throws IOException {
		writeFrame(OP_PING, new byte[0]);
	}

	@Override
	protected void onBeforeClose() {
		sendCloseFrame(CLOSE_NORMAL, null);
	}

	/** Sends a close frame with a reason, then tears the connection down. */
	public void closeWith(int code, String reason) {
		if (reason != null) {
			SmpApiMod.LOGGER.debug("[smpapi] Closing {}: {} ({})", label(), reason, code);
		}

		sendCloseFrame(code, reason);
		close();
	}

	private void sendCloseFrame(int code, String reason) {
		if (closeFrameSent) {
			return;
		}

		closeFrameSent = true;

		try {
			byte[] reasonBytes = reason == null
					? new byte[0]
					: reason.getBytes(StandardCharsets.UTF_8);

			if (reasonBytes.length > 123) {
				reasonBytes = java.util.Arrays.copyOf(reasonBytes, 123);
			}

			byte[] payload = new byte[2 + reasonBytes.length];
			payload[0] = (byte) ((code >> 8) & 0xFF);
			payload[1] = (byte) (code & 0xFF);
			System.arraycopy(reasonBytes, 0, payload, 2, reasonBytes.length);

			writeFrame(OP_CLOSE, payload);
		} catch (IOException e) {
			// The peer is already gone; nothing to say.
		}
	}

	private void writeFrame(int opcode, byte[] payload) throws IOException {
		if (closeFrameSent && opcode != OP_CLOSE) {
			return;
		}

		synchronized (writeLock) {
			out.write(0x80 | opcode);

			int length = payload.length;

			if (length < 126) {
				out.write(length);
			} else if (length <= 0xFFFF) {
				out.write(126);
				out.write((length >> 8) & 0xFF);
				out.write(length & 0xFF);
			} else {
				out.write(127);

				for (int shift = 56; shift >= 0; shift -= 8) {
					out.write((int) ((((long) length) >> shift) & 0xFF));
				}
			}

			out.write(payload);
			out.flush();
		}
	}
}
