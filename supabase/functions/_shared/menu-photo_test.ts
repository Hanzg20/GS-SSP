import { assertEquals } from "https://deno.land/std@0.224.0/assert/mod.ts";
import { imageDataUrl, toDishes, toPrice } from "./menu-photo.ts";

Deno.test("prices: plain amounts only", () => {
  assertEquals(toPrice(12.95), 12.95);
  assertEquals(toPrice("$12.95"), 12.95);
  assertEquals(toPrice("12,95"), 12.95);
  assertEquals(toPrice("9"), 9);
  assertEquals(toPrice("MP"), null);
  assertEquals(toPrice("9.95-12.95"), null);
  assertEquals(toPrice(0), null);
  assertEquals(toPrice(1500), null);
  assertEquals(toPrice(12.955), null);
  assertEquals(toPrice(null), null);
});

Deno.test("dishes: named, trimmed, repeats dropped, text around the JSON ignored", () => {
  const raw = 'Here you go:\n{"dishes":[' +
    '{"name":"  红烧牛肉面 Braised Beef Noodle ","name_zh":"红烧牛肉面","name_en":"Braised Beef Noodle","price":"$13.95","category":"面类 Noodles"},' +
    '{"name":"红烧牛肉面 Braised Beef Noodle","price":13.95},' +
    '{"name":"Pho (L)","price":"market"},' +
    '{"name":"","price":5},' +
    '"junk",' +
    '{"name":"Spring Roll","price":4.5,"description":"two pieces"}]}';
  const d = toDishes(raw);
  assertEquals(d.length, 3);
  assertEquals(d[0], { name: "红烧牛肉面 Braised Beef Noodle", name_zh: "红烧牛肉面", name_en: "Braised Beef Noodle", price: 13.95, category: "面类 Noodles", description: null });
  assertEquals(d[1].price, null);
  assertEquals(d[2].description, "two pieces");
});

Deno.test("dishes: nothing readable", () => {
  assertEquals(toDishes("sorry"), []);
  assertEquals(toDishes('{"dishes":"none"}'), []);
  assertEquals(toDishes('{"dishes":[{"name":"A","price":1}]', 5), []);
});

Deno.test("dishes: capped", () => {
  const many = JSON.stringify({ dishes: Array.from({ length: 10 }, (_, i) => ({ name: `D${i}`, price: i + 1 })) });
  assertEquals(toDishes(many, 4).length, 4);
});

Deno.test("images: data URLs of photos only, size-capped", () => {
  assertEquals(imageDataUrl("data:image/jpeg;base64,/9j/AAAA"), "data:image/jpeg;base64,/9j/AAAA");
  assertEquals(imageDataUrl("data:image/gif;base64,R0lG"), null);
  assertEquals(imageDataUrl("https://example.com/a.jpg"), null);
  assertEquals(imageDataUrl("data:image/png;base64," + "A".repeat(2000), 1000), null);
});
