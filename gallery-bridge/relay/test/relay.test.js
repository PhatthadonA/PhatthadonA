import assert from "node:assert/strict";
import { createHash, randomBytes } from "node:crypto";
import { after, before, test } from "node:test";
import { Client } from "@modelcontextprotocol/sdk/client/index.js";
import { StreamableHTTPClientTransport } from "@modelcontextprotocol/sdk/client/streamableHttp.js";
import { unstable_startWorker } from "wrangler";
import WebSocket from "ws";

let worker, base;
before(async () => {
  worker = await unstable_startWorker({
    config: "wrangler.jsonc",
    bindings: { TIMEOUT_MS: { type: "plain_text", value: "500" } },
    dev: { server: { port: 0 }, inspector: false, watch: false, persist: false },
  });
  base = (await worker.url).origin;
});
after(() => worker.dispose());

const newKey = () => randomBytes(32).toString("base64url");
const claudeKey = (phoneKey) => createHash("sha256").update(`gallery-bridge/claude/v1:${phoneKey}`).digest("base64url");

/** A phone that answers each request with answer(message); undefined means it stays silent. */
function connectPhone(key, answer) {
  const socket = new WebSocket(`${base.replace("http", "ws")}/phone`, { headers: { Authorization: `Bearer ${key}` } });
  socket.on("message", (data) => {
    const { id, body } = JSON.parse(data);
    const result = answer(JSON.parse(body));
    if (result !== undefined) socket.send(JSON.stringify({ id, body: JSON.stringify(result) }));
  });
  return new Promise((resolve, reject) => socket.once("open", () => resolve(socket)).once("error", reject));
}

const post = (key, message) =>
  fetch(`${base}/mcp`, { method: "POST", headers: { Authorization: `Bearer ${key}` }, body: JSON.stringify(message) });
const call = async (key, id = 1) => (await post(key, { jsonrpc: "2.0", id, method: "tools/call", params: {} })).json();
const echo = (name) => (m) => ({ jsonrpc: "2.0", id: m.id, result: { name } });

test("requests without a well-formed key are refused", async () => {
  assert.equal((await fetch(`${base}/mcp`, { method: "POST", body: "{}" })).status, 401);
  assert.equal((await post("short", {})).status, 401);
  assert.equal((await fetch(`${base}/mcp`, { headers: { Authorization: `Bearer ${newKey()}` } })).status, 405);
});

test("each key reaches only its own phone, and answers are not mixed up", async () => {
  const [a, b] = [newKey(), newKey()];
  const phones = [await connectPhone(a, echo("a")), await connectPhone(b, echo("b"))];
  const replies = await Promise.all(Array.from({ length: 20 }, (_, i) => call(claudeKey(i % 2 ? a : b), i)));
  replies.forEach((r, i) => assert.deepEqual(r, { jsonrpc: "2.0", id: i, result: { name: i % 2 ? "a" : "b" } }));
  phones.forEach((p) => p.close());
});

test("keys work in one direction only", async () => {
  const key = newKey();
  const phone = await connectPhone(key, echo("real"));
  // The phone's key is not Claude's key...
  assert.match((await call(key)).result.content[0].text, /not connected/);
  // ...and Claude's key cannot stand in for the phone.
  const impostor = await connectPhone(claudeKey(key), echo("impostor"));
  assert.equal((await call(claudeKey(key))).result.name, "real");
  phone.close();
  impostor.close();
});

test("an absent, silent or vanishing phone gives a readable error", async () => {
  assert.match((await call(claudeKey(newKey()))).result.content[0].text, /not connected/);
  const init = await (await post(claudeKey(newKey()), { jsonrpc: "2.0", id: 1, method: "initialize" })).json();
  assert.match(init.error.message, /not connected/);

  const silent = newKey();
  const phone = await connectPhone(silent, () => undefined);
  assert.match((await call(claudeKey(silent))).result.content[0].text, /in time/);
  phone.close();

  const leaving = newKey();
  const gone = await connectPhone(leaving, () => void gone.close());
  assert.match((await call(claudeKey(leaving))).result.content[0].text, /lost/);
});

test("a reconnecting phone replaces its old connection", async () => {
  const key = newKey();
  const old = await connectPhone(key, echo("old"));
  const closed = new Promise((resolve) => old.once("close", resolve));
  const fresh = await connectPhone(key, echo("fresh"));
  assert.equal(await closed, 4000);
  assert.equal((await call(claudeKey(key))).result.name, "fresh");
  fresh.close();
});

test("large answers pass through", async () => {
  const key = newKey();
  const phone = await connectPhone(key, (m) => ({ jsonrpc: "2.0", id: m.id, result: { data: "x".repeat(400_000) } }));
  assert.equal((await call(claudeKey(key))).result.data.length, 400_000);
  phone.close();
});

test("the official MCP client can connect", async () => {
  const key = newKey();
  const phone = await connectPhone(key, (m) => ({
    jsonrpc: "2.0",
    id: m.id,
    result: m.method === "initialize"
      ? { protocolVersion: m.params.protocolVersion, capabilities: { tools: {} }, serverInfo: { name: "p", version: "1" } }
      : { tools: [{ name: "t", inputSchema: { type: "object" } }] },
  }));
  const client = new Client({ name: "test", version: "1" });
  await client.connect(new StreamableHTTPClientTransport(new URL(`${base}/mcp`), {
    requestInit: { headers: { Authorization: `Bearer ${claudeKey(key)}` } },
  }));
  assert.equal((await client.listTools()).tools[0].name, "t");
  await client.close();
  phone.close();
});
