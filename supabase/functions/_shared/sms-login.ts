// Signing in with a texted code (arke-login): the parts that need no database. docs/migrations/2026-12-01_arke_login.sql

// Canadian area codes (en.wikipedia.org "Telephone numbers in Canada", read 2026-12-01). Not all of +1: that also has
// the US and Caribbean countries whose texts cost much more, which is what people who make a site send texts are
// after. A new Canadian code must be added here; its customers can still order without signing in.
const CANADA = new Set((
  "204 226 236 249 250 257 263 289 306 343 354 365 367 368 382 403 416 418 428 431 437 438 450 468 474 506 514 519 " +
  "548 579 581 584 587 604 613 639 647 672 683 705 709 742 753 778 780 782 807 819 825 867 873 879 902 905 942"
).split(" "));

/** A Canadian number as 10 digits ("6135550100"), however it was typed; null when it isn't one. */
export function canadianPhone(typed: string): string | null {
  const t = typed.trim();
  if (!/^[+0-9() .\-]{10,20}$/.test(t)) return null;
  let d = t.replace(/\D/g, "");
  if (t.startsWith("+") && !(d.length === 11 && d.startsWith("1"))) return null; // +61... is Australia, not 613
  if (d.length === 11 && d.startsWith("1")) d = d.slice(1);
  return /^[2-9]\d{2}[2-9]\d{6}$/.test(d) && CANADA.has(d.slice(0, 3)) ? d : null;
}

/** Six random digits, every code equally likely. */
export function newCode(): string {
  const n = new Uint32Array(1);
  do crypto.getRandomValues(n); while (n[0] >= 4_294_000_000);
  return String(n[0] % 1_000_000).padStart(6, "0");
}

const hex = (b: ArrayBuffer | Uint8Array) => [...new Uint8Array(b as ArrayBuffer)].map((x) => x.toString(16).padStart(2, "0")).join("");

/** A session token: 32 random bytes. */
export function newToken(): string {
  return hex(crypto.getRandomValues(new Uint8Array(32)));
}

export async function sha256(text: string): Promise<string> {
  return hex(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(text)));
}

/** Keyed hash, for what is too short to hide behind a plain one (codes, IP addresses). */
export async function keyedHash(secret: string, text: string): Promise<string> {
  const key = await crypto.subtle.importKey("raw", new TextEncoder().encode(`arke-login:${secret}`), { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
  return hex(await crypto.subtle.sign("HMAC", key, new TextEncoder().encode(text)));
}

/** The text. The store's name is cut so that Chinese / Arabic still fit one 70-character message. */
export function codeText(code: string, store: string, lang: string): string {
  const s = [...store.replace(/\s+/g, " ").trim()].slice(0, 20).join("");
  switch (lang) {
    case "zh": return `${s}：验证码 ${code}，10 分钟内有效，请勿告诉他人。`;
    case "fr": return `${s} : votre code est ${code}. Valable 10 min. Ne le partagez pas.`;
    case "ar": return `${s}: رمزك ${code} صالح 10 دقائق. لا تشاركه.`;
    default: return `${s}: your code is ${code}. Valid for 10 min. Don't share it.`;
  }
}
