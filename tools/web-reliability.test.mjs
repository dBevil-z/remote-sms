import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";
import { setImmediate } from "node:timers/promises";
import { runInNewContext } from "node:vm";

const html = readFileSync(new URL("../android/app/src/main/assets/index.html", import.meta.url), "utf8");
const script = html.split("<script>")[1].split("</script>")[0];

test("a stalled device check and a truncated response do not block SMS, POST is never retried", async () => {
  const elements = {};
  const select = id => elements[id] ??= { value: "", classList: { add() {}, remove() {} } };
  let reads = 0, sends = 0;
  runInNewContext(script, {
    URLSearchParams, AbortController,
    location: { search: "" },
    localStorage: { getItem: key => key === "smsToken" ? "test" : null },
    document: { querySelector: select, querySelectorAll: () => [] },
    window: { addEventListener() {} },
    setInterval() {},
    setTimeout(fn, delay) {
      if (delay < 8000) queueMicrotask(fn);
    },
    clearTimeout() {},
    async fetch(url) {
      if (url === "/api/device") return new Promise(() => {});
      if (url.startsWith("/api/messages")) {
        if (++reads === 1) return new Response('{"messages":[');
        return Response.json({ messages: [{ body: "test message", receivedAt: 1 }], total: 1 });
      }
      if (url === "/api/send") {
        sends++;
        return Response.json({}, { status: 503 });
      }
      return Response.json({});
    }
  });
  await setImmediate();
  assert.equal(reads, 2);
  assert.match(select("#messages").innerHTML, /test message/);
  await select("#sendSms").onclick();
  assert.equal(sends, 1);
});
