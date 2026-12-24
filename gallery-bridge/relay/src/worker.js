// Passes MCP requests from Claude to a phone that has connected out to us, and the answers back.
// It stores nothing. Each pairing gets its own Durable Object, found by hashing Claude's key:
//   phone key --hash--> Claude's key --hash--> room name
// so holding one key never reveals the key before it, and no secret needs to be configured here.
import { DurableObject } from "cloudflare:workers";

const KEY = /^Bearer ([A-Za-z0-9_-]{43})$/i;
const MAX_REQUEST_BYTES = 512 * 1024;
const REPLACED = 4000;

export default {
  async fetch(request, env) {
    const { pathname } = new URL(request.url);
    if (pathname !== "/mcp" && pathname !== "/phone") {
      return new Response("Gallery Bridge relay\n", { status: pathname === "/" ? 200 : 404 });
    }
    const key = KEY.exec(request.headers.get("Authorization") ?? "")?.[1];
    if (!key) return new Response("Missing or malformed key\n", { status: 401 });

    if (pathname === "/phone") {
      if (request.headers.get("Upgrade")?.toLowerCase() !== "websocket") {
        return new Response("Expected a WebSocket\n", { status: 426 });
      }
      const claudeKey = await sha256(`gallery-bridge/claude/v1:${key}`);
      return (await room(env, claudeKey)).fetch(request);
    }

    // Stateless Streamable HTTP: no server-initiated stream (GET) and no session to end (DELETE).
    if (request.method !== "POST") return new Response(null, { status: 405, headers: { Allow: "POST" } });
    const body = await request.text();
    if (body.length > MAX_REQUEST_BYTES) return new Response("Request too large\n", { status: 413 });
    let message;
    try {
      message = JSON.parse(body);
    } catch {
      return json({ jsonrpc: "2.0", id: null, error: { code: -32700, message: "Parse error" } }, 400);
    }
    const id = message?.id;
    // Notifications need no answer, and the phone keeps no session that would care about them.
    if (id === undefined) return new Response(null, { status: 202 });

    const answer = await (await room(env, key)).ask(body);
    if (answer.body) return new Response(answer.body, { headers: { "Content-Type": "application/json" } });
    // As a tool result, Claude can read the problem and tell the owner what to do.
    if (message.method === "tools/call") {
      return json({ jsonrpc: "2.0", id, result: { content: [{ type: "text", text: answer.problem }], isError: true } });
    }
    return json({ jsonrpc: "2.0", id, error: { code: -32000, message: answer.problem } });
  },
};

export class Room extends DurableObject {
  waiting = new Map();

  async fetch() {
    const [client, server] = Object.values(new WebSocketPair());
    for (const old of this.ctx.getWebSockets()) old.close(REPLACED, "replaced");
    this.ctx.acceptWebSocket(server);
    return new Response(null, { status: 101, webSocket: client });
  }

  /** Sends one request to the phone. Resolves to { body } or { problem }. */
  async ask(body) {
    const phone = this.ctx.getWebSockets().filter((s) => s.readyState === WebSocket.OPEN).at(-1);
    if (!phone) {
      return { problem: "The phone is not connected. Ask the owner to open the Gallery Bridge app and turn the connection on." };
    }
    const id = crypto.randomUUID();
    const { promise, resolve } = Promise.withResolvers();
    const timer = setTimeout(
      () => resolve({ problem: "The phone did not answer in time. Ask the owner to check the Gallery Bridge app." }),
      Number(this.env.TIMEOUT_MS ?? 200_000),
    );
    this.waiting.set(id, { phone, resolve });
    try {
      phone.send(JSON.stringify({ id, body }));
      return await promise;
    } catch {
      return { problem: "The connection to the phone was lost. Try again shortly." };
    } finally {
      clearTimeout(timer);
      this.waiting.delete(id);
    }
  }

  webSocketMessage(socket, text) {
    let reply;
    try {
      reply = JSON.parse(text);
    } catch {
      return;
    }
    this.waiting.get(reply.id)?.resolve(reply.body ? { body: reply.body } : { problem: "The phone sent no answer." });
  }

  webSocketClose(socket) {
    this.dropped(socket);
  }

  webSocketError(socket) {
    this.dropped(socket);
  }

  dropped(socket) {
    for (const { phone, resolve } of this.waiting.values()) {
      if (phone === socket) resolve({ problem: "The connection to the phone was lost. Try again shortly." });
    }
  }
}

async function room(env, claudeKey) {
  return env.ROOM.get(env.ROOM.idFromName(await sha256(`gallery-bridge/room/v1:${claudeKey}`)));
}

async function sha256(text) {
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(text));
  return btoa(String.fromCharCode(...new Uint8Array(digest))).replaceAll("+", "-").replaceAll("/", "_").replaceAll("=", "");
}

function json(value, status = 200) {
  return Response.json(value, { status });
}
