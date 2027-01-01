# Bomboclart SMP API

A server-side **Fabric mod** for the Bomboclart SMP that opens a small HTTP + WebSocket API on the
Minecraft server, so [`bomboclart-smp-server/web`](https://github.com/rarrichurro/bomboclart-smp-server)
can:

- **show a live feed** of join, leave, death, advancement and chat events,
- **send chat into the game** under a nickname chosen on the site,
- **list the mods the server actually loaded**, each with its own icon.

> It is called a "plugin" out of habit — the server is Fabric, not Bukkit/Paper, so this is a mod.
> It only runs server-side; players do not need to install anything.

Built and tested against the exact versions in `bomboclart-smp-server/compose.yaml`:
Minecraft **26.4.1**, Fabric Loader **0.20.1**, Fabric API **0.170.1+26.4.1**, Java **25**.

---

## Quick start

### 1. Build

```bash
./gradlew build
```

The jar lands in `build/libs/smpapi-<version>.jar` (ignore the `-sources` one). Prebuilt jars are on
the [releases page](https://github.com/rarrichurro/bomboclart-smp-api-plugin/releases).

### 2. Install into the server

`itzg/minecraft-server` syncs anything mounted at `/mods` into `/data/mods` on startup, so put the
jar in a `mods/` folder next to `compose.yaml` and mount it:

```yaml
services:
  mc:
    ports:
      - "25565:25565"
      - "8123:8123"
      - "24454:24454/udp"
      # Only needed if something OUTSIDE the compose network talks to the API.
      # The web container reaches it as http://mc:8765 without publishing anything.
      # - "8765:8765"
    volumes:
      - minecraft_data:/data
      - ./mods:/mods

  web:
    environment:
      - SMP_API_URL=http://mc:8765
      - SMP_API_TOKEN=${SMP_API_TOKEN}
```

### 3. Grab the generated token

On first start the mod writes `config/smpapi.json` with a fresh random token:

```bash
docker compose exec mc cat /data/config/smpapi.json
```

Put that value in the `.env` next to `compose.yaml` as `SMP_API_TOKEN=…` and restart `web`. The
token never needs to reach a browser — the site proxies every call (see
[Using it from the site](#using-it-from-the-site)).

### 4. Check it

```bash
docker compose exec mc curl -s localhost:8765/v1/health
# {"ok":true,"protocol":1}

docker compose exec mc curl -s -H "Authorization: Bearer $SMP_API_TOKEN" localhost:8765/v1/status
```

---

## Configuration

`config/smpapi.json`, inside the server's data volume. Every value is optional; missing ones fall
back to the defaults below and out-of-range values are clamped rather than rejected.

```jsonc
{
  "enabled": true,
  "bindAddress": "0.0.0.0",   // inside a container this must not be 127.0.0.1
  "port": 8765,
  "token": "…",               // generated on first run; blank means "generate a new one"
  "allowedOrigins": [],       // CORS. Empty = no CORS headers, which is the right default
  "historySize": 200,         // events kept for replay after a reconnect
  "maxConnections": 32,
  "includeComponentJson": true, // send the raw Minecraft text component next to the plain string
  "keepAliveSeconds": 25,

  "chat": {
    "enabled": true,
    "format": "&9[Web] &7<&b%nickname%&7> &r%message%",
    "discordFormat": "&6[&9Discord&6] &r<%nickname%> %message%", // for "source": "discord"
    "maxNicknameLength": 24,
    "maxMessageLength": 256,
    "rateLimitPerMinute": 30  // per remote address, shared by HTTP and WebSocket
  },

  "events": {
    "join": true,
    "leave": true,
    "death": true,
    "advancement": true,
    "chat": true              // relay in-game chat to the site
  }
}
```

The config is read once at startup; restart the server after editing it.

### About `chat.format`

`&` colour codes are translated to `§`, then `%nickname%` and `%message%` are substituted — in that
order, in a single pass. A visitor cannot smuggle formatting or a second chat line through either
placeholder: `§` and control characters are stripped from both values before they are inserted.

---

## API

Everything except `/v1/health` requires the token:

```
Authorization: Bearer <token>
```

For transports that cannot set headers, the token may also be given as `?token=<token>`, or — for
browser WebSockets — as a subprotocol pair: `new WebSocket(url, ["bearer", token])`.

| Method | Path | Purpose |
| ------ | ---- | ------- |
| `GET`  | `/v1/health` | Liveness. No auth. |
| `GET`  | `/v1/status` | Version, uptime, player counts, MSPT/TPS. |
| `GET`  | `/v1/events` | Recent events as JSON (`?since=`, `?limit=`). |
| `GET`  | `/v1/events` + `Upgrade: websocket` | Live feed, and the channel for sending chat. |
| `GET`  | `/v1/events/sse` | Same feed as Server-Sent Events (`?since=`, `?backfill=`, `Last-Event-ID`). |
| `POST` | `/v1/chat` | Send one chat message. |
| `GET`  | `/v1/serverlist` | The server-list ping: MOTD, icon, version, protocol, max players. Cacheable. |
| `GET`  | `/v1/players` | Who is online. Add `Upgrade: websocket`, or use `/v1/players/sse`, to stream it. |
| `GET`  | `/v1/mods` | Installed mods (`?nested=true`, `?builtin=true`). |
| `GET`  | `/v1/mods/{id}/icon` | That mod's icon, straight out of its jar. |

Plain HTTP responses always close the connection — there is no keep-alive.

### The feed

Every event is one JSON object:

```jsonc
{
  "type": "player_death",
  "seq": 42,                    // monotonic within a server session
  "time": 1786624279540,        // epoch millis
  "player": { "uuid": "…", "name": "Steve" },
  "text": "Steve was slain by Zombie",
  "component": { … },           // raw Minecraft text component, for styled rendering
  "damageType": "mob",
  "killer": { "name": "Zombie", "isPlayer": false }
}
```

| `type` | Extra fields |
| ------ | ------------ |
| `hello` | `protocol`, `sessionId`, `seq`, `mod`, `minecraft`, `chatEnabled` — always the first frame |
| `player_join` / `player_leave` | `player`, `text`, `online` |
| `player_death` | `player`, `text`, `damageType`, `killer?` |
| `player_advancement` | `player`, `text`, `advancement: { id, frame, title, description }` |
| `player_chat` | `player`, `message`, `text` |
| `web_chat` | `nickname`, `message`, `text` — echo of a message the site sent |
| `discord_chat` | the same, for a message sent with `"source": "discord"` |
| `server_started` / `server_stopping` | `minecraft`, `mod` |

`frame` is `task`, `goal` or `challenge` — the same three shapes vanilla uses in the chat line.

**Reconnecting.** `seq` restarts at 1 every server boot, so the `hello` frame carries a
`sessionId`. Replay what you missed with `?since=<last seq>` **only when the `sessionId` matches the
one you saw before**; otherwise ask for `?backfill=<n>` and start fresh. `EventSource` does this for
you over SSE via `Last-Event-ID`.

### Sending chat

```bash
curl -X POST localhost:8765/v1/chat \
  -H "Authorization: Bearer $SMP_API_TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"nickname":"River","message":"hello from the site"}'
```

`200 {"ok":true}` means accepted, not yet broadcast — the message is handed to the server thread and
appears in game a tick later, then comes back to every feed listener as a `web_chat` event.

Add `"source": "discord"` for a message from Discord. It gets `chat.discordFormat` in game and comes
back as `discord_chat`, so a bridge can tell its own messages apart. This works over the WebSocket too.

Errors are `{"ok":false,"error":"<code>","message":"…"}` with codes `bad_nickname`, `bad_message`, `bad_source`,
`rate_limited` (429), `chat_disabled` / `server_unavailable` (503).

Over the WebSocket, send:

```json
{ "type": "chat", "id": "your-correlation-id", "nickname": "River", "message": "hello" }
```

and you get back `{"type":"ok","id":"your-correlation-id"}` or
`{"type":"error","id":…,"code":…,"message":…}`. The ack and the resulting `web_chat` event are
independent frames and may arrive in either order — that is what `id` is for. `{"type":"ping"}` is
answered with `{"type":"pong"}` if you want an application-level heartbeat on top of the protocol
pings the server already sends every `keepAliveSeconds`.

### Server list and players

`GET /v1/serverlist` is the server-list ping a Minecraft client would see, so a website does not
need a third-party status service:

```json
{
  "online": true,
  "port": 25565,
  "motd": { "raw": "A Minecraft Server", "clean": "A Minecraft Server" },
  "version": "1.21.11",
  "protocol": 774,
  "icon": "data:image/png;base64,…",
  "players": { "max": 20 }
}
```

It is deliberately the *slow* half — MOTD, icon and version change about as often as the server
restarts — so it is plain HTTP with `Cache-Control: public, max-age=60`.

Who is actually online is the fast half, and lives on **`/v1/players`**: fetch it, or stream it with
`Upgrade: websocket` or `/v1/players/sse`. The stream opens with the current list and then pushes a
new one whenever somebody joins or leaves — no polling, and nothing is sent while nothing changes.

```json
{ "type": "players", "online": 2, "max": 20, "list": [{ "uuid": "…", "name": "Steve" }] }
```

### The mod list

`GET /v1/mods` reports what the server **actually loaded**, rather than what `compose.yaml` says it
should have:

```json
{
  "mods": [
    {
      "id": "lithium",
      "name": "Lithium",
      "version": "0.21.2+mc1.21.11",
      "description": "No-compromise game logic optimization mod.",
      "type": "fabric",
      "environment": "universal",
      "nested": false,
      "authors": ["JellySquid"],
      "license": ["LGPL-3.0-only"],
      "contact": { "homepage": "…", "sources": "…", "issues": "…" },
      "hasIcon": true,
      "icon": "/v1/mods/lithium/icon"
    }
  ]
}
```

By default nested jar-in-jar libraries (all the `fabric-api-*` submodules) and built-ins
(`minecraft`, `java`) are left out; add `?nested=true` / `?builtin=true` to see them.

`icon` is a **relative** path on purpose: the site proxies it so the token stays server-side. The
image is whatever the mod ships in its own jar, served with `Cache-Control: public, max-age=3600`.

---

## Using it from the site

These go in `bomboclart-smp-server/web`. All three keep `SMP_API_TOKEN` on the server —
no browser ever sees it.

### Feed (SSE proxy)

`app/api/feed/route.ts`:

```ts
import type { NextRequest } from "next/server";

export const runtime = "nodejs";
export const dynamic = "force-dynamic";

export async function GET(req: NextRequest) {
  const since =
    req.nextUrl.searchParams.get("since") ?? req.headers.get("last-event-id");

  const url = new URL("/v1/events/sse", process.env.SMP_API_URL!);
  url.searchParams.set("backfill", "30");
  if (since) url.searchParams.set("since", since);

  const upstream = await fetch(url, {
    headers: { Authorization: `Bearer ${process.env.SMP_API_TOKEN!}` },
    signal: req.signal, // browser closes the tab -> we drop the upstream connection
    cache: "no-store",
  });

  if (!upstream.ok || !upstream.body) {
    return new Response("feed unavailable", { status: 502 });
  }

  return new Response(upstream.body, {
    headers: {
      "Content-Type": "text/event-stream; charset=utf-8",
      "Cache-Control": "no-store, no-transform",
      "X-Accel-Buffering": "no",
    },
  });
}
```

Client side, `EventSource` handles reconnects and `Last-Event-ID` on its own:

```tsx
"use client";

import { useEffect, useState } from "react";

export type FeedEvent = {
  type: string;
  seq: number;
  time: number;
  text?: string;
  player?: { uuid: string; name: string };
  nickname?: string;
  message?: string;
};

export function useServerFeed(limit = 50) {
  const [events, setEvents] = useState<FeedEvent[]>([]);

  useEffect(() => {
    const source = new EventSource("/api/feed");

    source.onmessage = (event) => {
      const data: FeedEvent = JSON.parse(event.data);
      if (data.type === "hello") return;
      setEvents((prev) => [...prev, data].slice(-limit));
    };

    return () => source.close();
  }, [limit]);

  return events;
}
```

Player heads still come from `mc-heads.net` — every event with a `player` carries their `uuid`.

### Chat

`app/api/chat/route.ts`:

```ts
export const runtime = "nodejs";

export async function POST(req: Request) {
  const { nickname, message } = await req.json();

  const upstream = await fetch(new URL("/v1/chat", process.env.SMP_API_URL!), {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      Authorization: `Bearer ${process.env.SMP_API_TOKEN!}`,
    },
    body: JSON.stringify({ nickname, message }),
    cache: "no-store",
  });

  return new Response(await upstream.text(), {
    status: upstream.status,
    headers: { "Content-Type": "application/json" },
  });
}
```

The mod rate-limits **per remote address**, and behind this proxy every visitor shares the web
container's address. Add your own per-visitor limit in this route before shipping it.

### Mods

Replaces the `compose.yaml` scraping in `app/api/mods/route.ts` — same idea, but sourced from the
running server, and mapped to the `ModData` shape the existing `Modlist` component expects:

```ts
export const revalidate = 30;

export async function GET() {
  const upstream = await fetch(new URL("/v1/mods", process.env.SMP_API_URL!), {
    headers: { Authorization: `Bearer ${process.env.SMP_API_TOKEN!}` },
    next: { revalidate: 30 },
  });

  if (!upstream.ok) return Response.json([], { status: 502 });

  const { mods } = await upstream.json();

  return Response.json(
    mods.map((mod: any) => ({
      id: mod.id,
      name: mod.name,
      description: mod.description,
      version: mod.version,
      thumbnail: mod.hasIcon ? `/api/mods/${mod.id}/icon` : "",
      url: mod.contact?.sources ?? mod.contact?.homepage ?? "",
      modrinthPageUrl: mod.contact?.homepage ?? "",
      clientSide: mod.environment === "server" ? "unsupported" : "optional",
      serverSide: mod.environment === "client" ? "unsupported" : "required",
    })),
  );
}
```

`app/api/mods/[id]/icon/route.ts`:

```ts
export async function GET(
  _req: Request,
  { params }: { params: Promise<{ id: string }> },
) {
  const { id } = await params;

  const upstream = await fetch(
    new URL(`/v1/mods/${encodeURIComponent(id)}/icon`, process.env.SMP_API_URL!),
    { headers: { Authorization: `Bearer ${process.env.SMP_API_TOKEN!}` } },
  );

  if (!upstream.ok) return new Response(null, { status: 404 });

  return new Response(upstream.body, {
    headers: {
      "Content-Type": upstream.headers.get("Content-Type") ?? "image/png",
      "Cache-Control": "public, max-age=3600",
    },
  });
}
```

### Or WebSocket, from any Node process

```js
import WebSocket from "ws";

const socket = new WebSocket(`${process.env.SMP_API_WS}/v1/events?backfill=30`, {
  headers: { Authorization: `Bearer ${process.env.SMP_API_TOKEN}` },
});

socket.on("message", (raw) => {
  const event = JSON.parse(raw.toString());
  if (event.type === "hello") return;
  console.log(event.type, event.text ?? "");
});

socket.send(JSON.stringify({ type: "chat", id: "1", nickname: "River", message: "hi" }));
```

---

## Notes and limitations

- **Deaths** are reported even when the `showDeathMessages` game rule is off — the site feed is a
  separate surface from in-game chat. **Advancements** are not: they are read at the exact point
  vanilla builds the announcement, so `announceAdvancements` and per-advancement "hidden from chat"
  flags are respected, and the feed shows precisely what chat shows.
- `text` is always **English**. It is rendered from the server's built-in `en_us` language file. Use
  `component` if you want to render it yourself with the viewer's own locale or with colours.
- Events live in memory only. A restart clears the history and resets `seq` (hence `sessionId`).
- A streaming client that stops reading gets 1024 queued frames of slack and is then disconnected,
  rather than being allowed to back up into the game thread.
- The mod list is cached at first request — it cannot change while the server is running.
- There are no in-game commands. The token lives in `config/smpapi.json`; anyone who can read that
  file is already an operator.
- `fabric.mod.json` allows `~26.4.1`, so a Minecraft patch release will load this mod. The two
  mixin targets are the only version-sensitive part — re-check them before bumping Minecraft, or the
  server will refuse to start with a mixin injection error.

## Development

```bash
./gradlew build        # jar in build/libs
./gradlew runServer    # dev server in run/ (you must accept the EULA in run/eula.txt first)
```

Layout:

```
src/main/java/com/pondeplu/smpapi/
├── SmpApiMod.java          entry point
├── SmpApiConfig.java       config/smpapi.json
├── ApiBackend.java         the only surface the network layer has into the game
├── feed/                   event bus, bounded history, sequence numbers
├── game/
│   ├── GameBridge.java     Minecraft events in, chat out
│   └── ModCatalog.java     installed mods + icons
├── http/                   HTTP, WebSocket (RFC 6455), SSE, auth, rate limiting
└── mixin/
    ├── ServerPlayerMixin.java      player deaths
    └── AdvancementTypeMixin.java   advancement announcements
```

Two mixins, both deliberate:

- `ServerPlayer#die` — Fabric's `ServerLivingEntityEvents.AFTER_DEATH` is injected into
  `LivingEntity#die`, and `ServerPlayer` overrides that method **without calling
  `super`**, so the event never fires for players.
- `AdvancementType#createAnnouncement` — Fabric API has no advancement event, and this is the
  one method vanilla calls to build the announcement (its only caller is `PlayerAdvancements`).

Everything else runs on public Fabric API events, and the HTTP/WebSocket stack is plain Java with no
third-party dependencies — nothing to bundle, nothing to keep in sync with the server's classpath.
