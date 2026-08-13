package com.pondeplu.smpapi.http;

/** Token bucket, one per remote address, so a chatty site cannot flood the server chat. */
public final class RateLimiter {
	private final double capacity;
	private final double refillPerMilli;

	private double tokens;
	private long lastMillis;

	/** @param perMinute permits per minute; {@code 0} or less means unlimited */
	public RateLimiter(int perMinute) {
		this.capacity = Math.max(0, perMinute);
		this.refillPerMilli = capacity / 60_000.0;
		this.tokens = capacity;
		this.lastMillis = System.nanoTime() / 1_000_000L;
	}

	public synchronized boolean tryAcquire() {
		if (capacity <= 0) {
			return true;
		}

		long now = System.nanoTime() / 1_000_000L;
		tokens = Math.min(capacity, tokens + (now - lastMillis) * refillPerMilli);
		lastMillis = now;

		if (tokens < 1.0) {
			return false;
		}

		tokens -= 1.0;
		return true;
	}
}
