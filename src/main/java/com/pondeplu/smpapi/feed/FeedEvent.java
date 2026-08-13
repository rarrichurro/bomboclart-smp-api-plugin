package com.pondeplu.smpapi.feed;

/**
 * One entry in the feed, already serialised.
 *
 * <p>Serialising once at publish time (instead of once per connected client) keeps the game thread
 * out of JSON encoding when several site instances are listening.
 *
 * @param seq  monotonically increasing within a server session, starts at 1
 * @param time epoch milliseconds
 * @param type event type, e.g. {@code player_join}
 * @param json the complete frame the client receives, including {@code seq}/{@code time}/{@code type}
 */
public record FeedEvent(long seq, long time, String type, String json) {
}
