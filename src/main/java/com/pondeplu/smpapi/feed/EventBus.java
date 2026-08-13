package com.pondeplu.smpapi.feed;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import com.pondeplu.smpapi.SmpApiMod;

/**
 * Fan-out point between the game thread and connected API clients.
 *
 * <p>Keeps a bounded history so a client that reconnects can ask for everything it missed with
 * {@code ?since=<seq>}. Sequence numbers restart at 1 every server boot, which is why every stream
 * starts with a {@code hello} frame carrying a {@link #sessionId()}: if the session id changed, the
 * client's saved {@code seq} is meaningless and it should ask for a plain backfill instead.
 */
public final class EventBus {
	private static final Gson GSON = new Gson();

	/** Implemented by streaming connections. Must not block: it is called from the game thread. */
	public interface Subscriber {
		void onFeedEvent(FeedEvent event);

		/** False once the connection is gone, so a dead subscriber is never registered. */
		default boolean isActive() {
			return true;
		}
	}

	private final Object lock = new Object();
	private final ArrayDeque<FeedEvent> history = new ArrayDeque<>();
	private final List<Subscriber> subscribers = new CopyOnWriteArrayList<>();
	private final String sessionId = UUID.randomUUID().toString();
	private final int historySize;

	private long seq;

	public EventBus(int historySize) {
		this.historySize = Math.max(0, historySize);
	}

	public String sessionId() {
		return sessionId;
	}

	public long currentSeq() {
		synchronized (lock) {
			return seq;
		}
	}

	public int subscriberCount() {
		return subscribers.size();
	}

	/**
	 * Publishes an event to every listener. Safe to call from any thread; in practice it is called
	 * from the server thread, so it never blocks on a slow client.
	 *
	 * @param payload event specific fields; {@code type}, {@code seq} and {@code time} are added here
	 */
	public FeedEvent publish(String type, JsonObject payload) {
		FeedEvent event;

		synchronized (lock) {
			long id = ++seq;
			long now = System.currentTimeMillis();

			JsonObject frame = new JsonObject();
			frame.addProperty("type", type);
			frame.addProperty("seq", id);
			frame.addProperty("time", now);

			if (payload != null) {
				for (Map.Entry<String, JsonElement> entry : payload.entrySet()) {
					frame.add(entry.getKey(), entry.getValue());
				}
			}

			event = new FeedEvent(id, now, type, GSON.toJson(frame));

			if (historySize > 0) {
				history.addLast(event);

				while (history.size() > historySize) {
					history.removeFirst();
				}
			}

			// Inside the lock so a client that subscribes concurrently cannot miss an event or see
			// it twice: subscribe() drains the history under the same lock.
			deliver(event);
		}

		return event;
	}

	private void deliver(FeedEvent event) {
		for (Subscriber subscriber : subscribers) {
			try {
				subscriber.onFeedEvent(event);
			} catch (Exception e) {
				SmpApiMod.LOGGER.warn("[smpapi] Feed subscriber failed, dropping event for it", e);
			}
		}
	}

	/**
	 * Registers a subscriber and replays history to it before any live event can arrive.
	 *
	 * @param sinceSeq       replay events newer than this sequence number, or {@code -1} to use
	 *                       {@code backfill} instead
	 * @param backfillLimit  how many recent events to replay when {@code sinceSeq} is not given
	 */
	public void subscribe(Subscriber subscriber, long sinceSeq, int backfillLimit) {
		synchronized (lock) {
			for (FeedEvent event : collect(sinceSeq, backfillLimit)) {
				try {
					subscriber.onFeedEvent(event);
				} catch (Exception e) {
					SmpApiMod.LOGGER.warn("[smpapi] Feed subscriber failed during backfill", e);
				}
			}

			// Backfill can fail (a client that is already gone, a queue that filled up), and that
			// path unsubscribes. Adding it afterwards would resurrect it and leak the entry.
			if (subscriber.isActive()) {
				subscribers.add(subscriber);
			}
		}
	}

	public void unsubscribe(Subscriber subscriber) {
		subscribers.remove(subscriber);
	}

	/** Snapshot of the retained history, oldest first. */
	public List<FeedEvent> recent(long sinceSeq, int limit) {
		synchronized (lock) {
			return collect(sinceSeq, limit);
		}
	}

	private List<FeedEvent> collect(long sinceSeq, int limit) {
		List<FeedEvent> out = new ArrayList<>();

		if (sinceSeq >= 0) {
			for (FeedEvent event : history) {
				if (event.seq() > sinceSeq) {
					out.add(event);
				}
			}
		} else if (limit > 0) {
			for (FeedEvent event : history) {
				out.add(event);
			}

			if (out.size() > limit) {
				out = new ArrayList<>(out.subList(out.size() - limit, out.size()));
			}
		}

		return out;
	}
}
