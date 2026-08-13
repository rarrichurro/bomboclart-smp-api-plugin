package com.pondeplu.smpapi.http;

import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

import com.pondeplu.smpapi.feed.EventBus;
import com.pondeplu.smpapi.feed.FeedEvent;

/**
 * Server-Sent Events fallback for the same feed.
 *
 * <p>Exists because a Next.js route handler can stream a response but cannot host a WebSocket
 * without a custom server. Each event is sent with its sequence number as the SSE id, so a browser
 * {@code EventSource} resumes with {@code Last-Event-ID} for free.
 */
public final class SseConnection extends StreamConnection {
	public SseConnection(Socket socket, OutputStream out, EventBus bus, int keepAliveSeconds,
			String label, Consumer<StreamConnection> onClose) {
		super(socket, out, bus, keepAliveSeconds, label, onClose);
	}

	/** Blocks on this thread until the client disconnects. */
	public void run() {
		runWriteLoop();
	}

	@Override
	public void onFeedEvent(FeedEvent event) {
		enqueue("id: " + event.seq() + "\ndata: " + event.json() + "\n\n");
	}

	@Override
	public void sendJson(String json) {
		enqueue("data: " + json + "\n\n");
	}

	@Override
	protected void writePayload(String payload) throws IOException {
		out.write(payload.getBytes(StandardCharsets.UTF_8));
		out.flush();
	}

	@Override
	protected void writeKeepAlive() throws IOException {
		// A comment line: ignored by EventSource, but it proves the socket is still there.
		out.write(": keep-alive\n\n".getBytes(StandardCharsets.US_ASCII));
		out.flush();
	}
}
