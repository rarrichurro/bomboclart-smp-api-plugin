package com.pondeplu.smpapi.http;

import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import com.pondeplu.smpapi.SmpApiMod;
import com.pondeplu.smpapi.feed.EventBus;
import com.pondeplu.smpapi.feed.FeedEvent;

/**
 * Shared machinery for the two streaming transports (WebSocket and SSE).
 *
 * <p>The game thread only ever hands an event to {@link #onFeedEvent}, which drops it in a bounded
 * queue and returns. Everything that can block — writing to a socket that stopped reading — happens
 * on the connection's own write loop. A client that cannot keep up fills its queue and gets
 * disconnected rather than stalling the server.
 */
public abstract class StreamConnection implements EventBus.Subscriber {
	private static final int QUEUE_CAPACITY = 1024;

	protected final Socket socket;
	protected final OutputStream out;

	private final BlockingQueue<String> outbound = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
	private final AtomicBoolean closed = new AtomicBoolean();
	private final EventBus bus;
	private final Consumer<StreamConnection> onClose;
	private final int keepAliveSeconds;
	private final String label;

	private volatile Thread writerThread;

	protected StreamConnection(Socket socket, OutputStream out, EventBus bus, int keepAliveSeconds,
			String label, Consumer<StreamConnection> onClose) {
		this.socket = socket;
		this.out = out;
		this.bus = bus;
		this.keepAliveSeconds = keepAliveSeconds;
		this.label = label;
		this.onClose = onClose;
	}

	public boolean isClosed() {
		return closed.get();
	}

	public String label() {
		return label;
	}

	@Override
	public boolean isActive() {
		return !closed.get();
	}

	@Override
	public void onFeedEvent(FeedEvent event) {
		sendJson(event.json());
	}

	/** Queues one JSON document, wrapped in whatever the transport needs. */
	public abstract void sendJson(String json);

	/** Queues a frame. Never blocks; disconnects the client if it has fallen too far behind. */
	public void enqueue(String payload) {
		if (closed.get()) {
			return;
		}

		if (!outbound.offer(payload)) {
			SmpApiMod.LOGGER.warn("[smpapi] {} is not keeping up ({} frames queued), disconnecting it",
					label, QUEUE_CAPACITY);
			close();
		}
	}

	/** Blocks until the connection is closed. Run it on whichever thread should own writing. */
	protected void runWriteLoop() {
		writerThread = Thread.currentThread();

		try {
			while (!closed.get()) {
				String payload = outbound.poll(keepAliveSeconds, TimeUnit.SECONDS);

				if (closed.get()) {
					break;
				}

				if (payload == null) {
					writeKeepAlive();
				} else {
					writePayload(payload);
				}
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		} catch (IOException e) {
			// Normal: the client went away.
		} finally {
			close();
		}
	}

	protected abstract void writePayload(String payload) throws IOException;

	protected abstract void writeKeepAlive() throws IOException;

	/** Last chance to say goodbye politely (a WebSocket close frame). Must not throw. */
	protected void onBeforeClose() {
	}

	public final void close() {
		if (!closed.compareAndSet(false, true)) {
			return;
		}

		bus.unsubscribe(this);

		try {
			onBeforeClose();
		} catch (Exception e) {
			// Ignored: we are closing anyway.
		}

		Thread writer = writerThread;

		if (writer != null && writer != Thread.currentThread()) {
			writer.interrupt();
		}

		try {
			socket.close();
		} catch (IOException e) {
			// Ignored.
		}

		try {
			onClose.accept(this);
		} catch (Exception e) {
			SmpApiMod.LOGGER.warn("[smpapi] Error while releasing {}", label, e);
		}
	}
}
