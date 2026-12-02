// Cael "menu from a photo" (owner 2026-12-02, docs/ourea_scan_improvements.md item 4): a model reads one photo of
// a paper menu; this file holds the prompt and turns its answer into dishes the owner then checks in Cael.
// Nothing here is saved: Cael shows every dish, the owner edits / unticks, and only then are products written.
// The model is never trusted for a number it couldn't read: a price that isn't a plain amount becomes null
// ("price?" in Cael, not saved until the owner types one).

export const MENU_PROMPT = `You read ONE photo of a restaurant's menu and list the dishes printed on it.
Reply with JSON only: {"dishes":[{"name":"...","name_zh":"...","name_en":"...","price":12.95,"category":"...","description":"..."}]}
Rules:
- Only dishes actually printed in the photo. Never add a dish, never guess a price.
- name: exactly as printed, in every language printed for it (e.g. "红烧牛肉面 Braised Beef Noodle"). Keep the menu's own number or code only if it is part of the name (e.g. "A1").
- name_zh / name_en: the Chinese / English part of the name when the menu prints it; otherwise leave it out.
- price: the number printed for the dish (12.95 for "$12.95" or "12.95"); null if no price is printed or you can't read it.
- A dish with several sizes or choices at different prices ("S 9.95 / L 12.95"): one entry per price, the size in brackets at the end of the name, e.g. "Pho (L)".
- Add-ons, extras, set-meal rules, taxes, phone numbers, opening hours: leave out.
- category: the section heading the dish is under, as printed ("Noodles", "面类 Noodles"); "" if none.
- description: a short printed description if there is one, else leave it out. Do not write your own.
- If the photo is not a menu or nothing is readable: {"dishes":[]}.`;

export type MenuDish = {
  name: string;
  name_zh: string | null;
  name_en: string | null;
  /** Dollars with cents (12.95); null = not printed / not readable -- the owner types it. */
  price: number | null;
  category: string;
  description: string | null;
};

const text = (v: unknown, max: number): string | null => {
  if (typeof v !== "string") return null;
  const s = v.replace(/\s+/g, " ").trim();
  return s ? s.slice(0, max) : null;
};

/** 12.95, "12.95", "$12.95", "12,95" -> 12.95; anything else (ranges, "MP", 0, huge) -> null. */
export function toPrice(v: unknown): number | null {
  let n: number;
  if (typeof v === "number") n = v;
  else if (typeof v === "string") {
    const s = v.trim().replace(/^\$\s*|\s*\$$/g, "").replace(/^(\d+),(\d{2})$/, "$1.$2");
    if (!/^\d{1,4}(\.\d{1,2})?$/.test(s)) return null;
    n = Number(s);
  } else return null;
  if (!isFinite(n) || n <= 0 || n >= 1000) return null;
  const r = Math.round(n * 100) / 100;
  return Math.abs(r - n) < 1e-9 ? r : null;  // more than cents: not a price the menu printed
}

/** The model's reply -> at most [max] dishes: named, trimmed, without exact repeats. */
export function toDishes(raw: string, max = 200): MenuDish[] {
  const m = raw.match(/\{[\s\S]*\}/);
  let o: any = {};
  try { o = m ? JSON.parse(m[0]) : {}; } catch { o = {}; }
  const list: unknown[] = Array.isArray(o?.dishes) ? o.dishes : [];
  const out: MenuDish[] = [];
  const seen = new Set<string>();
  for (const d of list) {
    if (!d || typeof d !== "object") continue;
    const r = d as Record<string, unknown>;
    const name = text(r.name, 120);
    if (!name) continue;
    const dish: MenuDish = {
      name,
      name_zh: text(r.name_zh, 120),
      name_en: text(r.name_en, 120),
      price: toPrice(r.price),
      category: text(r.category, 60) ?? "",
      description: text(r.description, 300),
    };
    const key = `${dish.name.toLowerCase()}|${dish.price}`;
    if (seen.has(key)) continue;
    seen.add(key);
    out.push(dish);
    if (out.length >= max) break;
  }
  return out;
}

/** "data:image/jpeg;base64,..." of a JPEG / PNG / WebP no bigger than [maxBytes] decoded; else null. */
export function imageDataUrl(v: unknown, maxBytes = 4_000_000): string | null {
  if (typeof v !== "string") return null;
  const m = v.match(/^data:(image\/(?:jpeg|png|webp));base64,([A-Za-z0-9+/]+={0,2})$/);
  if (!m) return null;
  if (Math.floor(m[2].length * 3 / 4) > maxBytes) return null;
  return v;
}
