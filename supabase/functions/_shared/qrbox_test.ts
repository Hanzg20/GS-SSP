import { assert, assertEquals } from "https://deno.land/std@0.224.0/assert/mod.ts";
import { hmacHex, sameHex, verifyBox } from "./qrbox.ts";

// RFC 4231 test case 2 ("Jefe" / "what do ya want for nothing?"), key given as hex.
Deno.test("hmacHex matches RFC 4231", async () => {
  const key = [..."Jefe"].map((c) => c.charCodeAt(0).toString(16).padStart(2, "0")).join("");
  assertEquals(await hmacHex(key, "what do ya want for nothing?"),
    "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843");
});

Deno.test("verifyBox: signature, body and clock", async () => {
  const key = "11".repeat(32);
  const now = 1_765_000_000_000;
  const body = '{"sn":"QR_TEST1","action":"poll"}';
  const sig = await hmacHex(key, `${now}.${body}`);
  assert(await verifyBox(key, String(now), body, sig, now + 5_000));
  assert(await verifyBox(key, String(now), body, sig.toUpperCase(), now));
  assert(!(await verifyBox(key, String(now), body + " ", sig, now)), "changed body");
  assert(!(await verifyBox("22".repeat(32), String(now), body, sig, now)), "other key");
  assert(!(await verifyBox(key, String(now), body, sig, now + 121_000)), "old");
  assert(!(await verifyBox(key, "x", body, sig, now)), "bad ts");
  assert(sameHex("ab", "ab") && !sameHex("ab", "ac") && !sameHex("ab", "abc"));
});
