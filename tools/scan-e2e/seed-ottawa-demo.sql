-- Ottawa sales demo stores (owner 2026-11-18): what we show restaurant owners on site and screenshot
-- for Xiaohongshu / Facebook. Two stores, generic dishes, made-up "GoldSky" brand names -- not any real
-- restaurant. Customer pages show brand_name, so screenshots never show the internal "测试 · ..." name.
-- Safe to run again (resets menu, tables, staff to this state); reset.sql-style cleanup at the bottom.
--
--   psql "$DB" -v ON_ERROR_STOP=1 -f tools/scan-e2e/seed-ottawa-demo.sql
--   psql "$DB" -v ON_ERROR_STOP=1 -v reset=1 -f tools/scan-e2e/seed-ottawa-demo.sql   (also clears orders)
--
--   中餐  GoldSky 演示小馆      QR <site>/?t=otwz00000000000000000000000000NN  (NN = 01-06)
--   中东  GoldSky Demo Grill   QR <site>/?t=otwl00000000000000000000000000NN  (NN = 01-06)
--   Terminal PIN 1234 manager / 5678 server (same test hashes as seed.sql).
--
-- The Chinese store uses the demo photos already on the scan site (web/ourea-scan/public/demo); dishes
-- without a photo there have none. Names in zh / en / fr / ar so the language switch has something to show.

BEGIN;

-- ── 中餐 ─────────────────────────────────────────────────────────────────────
INSERT INTO organizations (id, name, brand_name)
VALUES ('e2e5ca03-0000-4000-8000-000000000001', '测试 · Ourea · 渥太华演示（中餐）', 'GoldSky 演示小馆')
ON CONFLICT (id) DO UPDATE SET name = EXCLUDED.name, brand_name = EXCLUDED.brand_name;

INSERT INTO locations (id, org_id, name, timezone)
VALUES ('e2e5ca03-0000-4000-8000-000000000002', 'e2e5ca03-0000-4000-8000-000000000001', 'Ottawa (demo)', 'America/Toronto')
ON CONFLICT (id) DO UPDATE SET name = EXCLUDED.name, timezone = EXCLUDED.timezone;

INSERT INTO products (id, org_id, vertical_type, name, price_cents, is_active, attributes) VALUES
  ('e2e5ca03-0000-4000-8001-000000000001', 'e2e5ca03-0000-4000-8000-000000000001', 'RETAIL', '红烧牛肉面', 1595, true, '{
     "category": "面食 Noodles", "description": "慢炖牛腱，手工拉面。Slow-braised beef shank, hand-pulled noodles.",
     "allergens": ["wheat", "soy"], "spice_level": 1,
     "image_url": "https://scan-order.si-sky.com/demo/beefnoodle.jpg?v=2",
     "name_i18n": {"en": "Braised Beef Noodle Soup", "fr": "Soupe de nouilles au bœuf braisé", "ar": "شوربة نودلز باللحم البقري المطهو"},
     "modifier_groups": [
       {"id":"spice","name":"辣度 Spice","required":true,"max_select":1,"options":[
         {"id":"s0","name":"不辣 Not spicy"},{"id":"s1","name":"微辣 Mild"},{"id":"s2","name":"中辣 Medium"}]},
       {"id":"addon","name":"加料 Add-ons","max_select":2,"options":[
         {"id":"egg","name":"加蛋 Egg","price_cents":150},{"id":"beef","name":"加牛肉 Extra beef","price_cents":350},
         {"id":"veg","name":"加青菜 Greens","price_cents":100}]}]}'::jsonb),
  ('e2e5ca03-0000-4000-8001-000000000002', 'e2e5ca03-0000-4000-8000-000000000001', 'RETAIL', '炸酱面', 1395, true, '{
     "category": "面食 Noodles", "description": "肉酱、黄瓜丝。Pork and bean sauce, cucumber.",
     "allergens": ["wheat", "soy"],
     "image_url": "https://scan-order.si-sky.com/demo/zhajiang.jpg?v=2",
     "name_i18n": {"en": "Zhajiang Noodles", "fr": "Nouilles zhajiang", "ar": "نودلز تشاجيانغ بصلصة الصويا"}}'::jsonb),
  ('e2e5ca03-0000-4000-8001-000000000003', 'e2e5ca03-0000-4000-8000-000000000001', 'RETAIL', '扬州炒饭', 1295, true, '{
     "category": "面食 Noodles", "description": "虾仁、叉烧、鸡蛋。Shrimp, BBQ pork, egg.",
     "allergens": ["egg", "crustacean", "soy"],
     "name_i18n": {"en": "Yangzhou Fried Rice", "fr": "Riz frit Yangzhou", "ar": "أرز مقلي على طريقة يانغتشو"}}'::jsonb),
  ('e2e5ca03-0000-4000-8001-000000000004', 'e2e5ca03-0000-4000-8000-000000000001', 'RETAIL', '猪肉白菜水饺（12只）', 1195, true, '{
     "category": "饺子 Dumplings", "description": "手工包，现煮。Handmade, boiled to order.",
     "allergens": ["wheat"],
     "image_url": "https://scan-order.si-sky.com/demo/pork_jiaozi.jpg?v=2",
     "name_i18n": {"en": "Pork & Napa Cabbage Dumplings (12)", "fr": "Raviolis porc et chou (12)", "ar": "زلابية لحم الخنزير والملفوف (١٢)"}}'::jsonb),
  ('e2e5ca03-0000-4000-8001-000000000005', 'e2e5ca03-0000-4000-8000-000000000001', 'RETAIL', '素三鲜水饺（12只）', 1095, true, '{
     "category": "饺子 Dumplings", "description": "韭菜、鸡蛋、木耳。Chives, egg, wood-ear mushroom.",
     "allergens": ["wheat", "egg"], "dietary": ["vegetarian"],
     "image_url": "https://scan-order.si-sky.com/demo/veg_jiaozi.jpg?v=2",
     "name_i18n": {"en": "Vegetable Dumplings (12)", "fr": "Raviolis aux légumes (12)", "ar": "زلابية بالخضار (١٢)"}}'::jsonb),
  ('e2e5ca03-0000-4000-8001-000000000006', 'e2e5ca03-0000-4000-8000-000000000001', 'RETAIL', '小笼包（6只）', 1195, true, '{
     "category": "饺子 Dumplings", "description": "猪肉汤包，小心烫。Pork soup dumplings -- careful, hot inside.",
     "allergens": ["wheat", "soy"],
     "image_url": "https://scan-order.si-sky.com/demo/xiaolongbao.jpg?v=2",
     "name_i18n": {"en": "Soup Dumplings (6)", "fr": "Xiaolongbao (6)", "ar": "زلابية الحساء (٦)"}}'::jsonb),
  ('e2e5ca03-0000-4000-8001-000000000007', 'e2e5ca03-0000-4000-8000-000000000001', 'RETAIL', '宫保鸡丁', 1695, true, '{
     "category": "热菜 Mains", "description": "鸡丁、花生、干辣椒。Chicken, peanuts, dried chili.",
     "allergens": ["peanut", "soy", "wheat"], "spice_level": 2,
     "name_i18n": {"en": "Kung Pao Chicken", "fr": "Poulet Kung Pao", "ar": "دجاج كونغ باو"}}'::jsonb),
  ('e2e5ca03-0000-4000-8001-000000000008', 'e2e5ca03-0000-4000-8000-000000000001', 'RETAIL', '麻婆豆腐', 1495, true, '{
     "category": "热菜 Mains", "description": "嫩豆腐、牛肉末、花椒。Soft tofu, minced beef, Sichuan pepper.",
     "allergens": ["soy"], "spice_level": 3,
     "name_i18n": {"en": "Mapo Tofu", "fr": "Tofu mapo", "ar": "توفو مابو الحار"}}'::jsonb),
  ('e2e5ca03-0000-4000-8001-000000000009', 'e2e5ca03-0000-4000-8000-000000000001', 'RETAIL', '拍黄瓜', 795, true, '{
     "category": "凉菜 Cold dishes", "description": "蒜香、醋。Garlic and black vinegar.",
     "allergens": ["soy"], "dietary": ["vegan", "vegetarian"],
     "image_url": "https://scan-order.si-sky.com/demo/cucumber.jpg?v=2",
     "name_i18n": {"en": "Smashed Cucumber Salad", "fr": "Salade de concombre écrasé", "ar": "سلطة خيار بالثوم"}}'::jsonb),
  ('e2e5ca03-0000-4000-8001-000000000010', 'e2e5ca03-0000-4000-8000-000000000001', 'RETAIL', '酸辣汤', 695, true, '{
     "category": "凉菜 Cold dishes", "description": "豆腐、木耳、鸡蛋。Tofu, wood-ear, egg.",
     "allergens": ["soy", "egg", "wheat"], "spice_level": 1,
     "name_i18n": {"en": "Hot & Sour Soup", "fr": "Soupe aigre-piquante", "ar": "شوربة حامضة حارة"}}'::jsonb),
  ('e2e5ca03-0000-4000-8001-000000000011', 'e2e5ca03-0000-4000-8000-000000000001', 'RETAIL', '珍珠奶茶', 595, true, '{
     "category": "饮料 Drinks", "allergens": ["milk"], "dietary": ["vegetarian"],
     "name_i18n": {"en": "Bubble Milk Tea", "fr": "Thé au lait aux perles", "ar": "شاي بالحليب واللؤلؤ"},
     "modifier_groups": [
       {"id":"sugar","name":"甜度 Sweetness","required":true,"max_select":1,"options":[
         {"id":"full","name":"正常 Regular"},{"id":"half","name":"半糖 Half"},{"id":"none","name":"无糖 No sugar"}]}]}'::jsonb),
  ('e2e5ca03-0000-4000-8001-000000000012', 'e2e5ca03-0000-4000-8000-000000000001', 'RETAIL', '可乐', 275, true, '{
     "category": "饮料 Drinks", "dietary": ["vegan"],
     "image_url": "https://scan-order.si-sky.com/demo/cola.jpg?v=2",
     "name_i18n": {"en": "Coca-Cola", "fr": "Coca-Cola", "ar": "كوكاكولا"}}'::jsonb)
ON CONFLICT (id) DO UPDATE SET
  org_id = EXCLUDED.org_id, vertical_type = EXCLUDED.vertical_type, name = EXCLUDED.name,
  price_cents = EXCLUDED.price_cents, is_active = EXCLUDED.is_active, attributes = EXCLUDED.attributes;

INSERT INTO dine.tables (id, org_id, name, area, seats, sort, is_active, qr_token) VALUES
  ('e2e5ca03-0000-4000-8002-000000000001', 'e2e5ca03-0000-4000-8000-000000000001', 'A1', '大厅', 4, 1, true, 'otwz0000000000000000000000000001'),
  ('e2e5ca03-0000-4000-8002-000000000002', 'e2e5ca03-0000-4000-8000-000000000001', 'A2', '大厅', 4, 2, true, 'otwz0000000000000000000000000002'),
  ('e2e5ca03-0000-4000-8002-000000000003', 'e2e5ca03-0000-4000-8000-000000000001', 'A3', '大厅', 4, 3, true, 'otwz0000000000000000000000000003'),
  ('e2e5ca03-0000-4000-8002-000000000004', 'e2e5ca03-0000-4000-8000-000000000001', 'B1', '靠窗', 2, 4, true, 'otwz0000000000000000000000000004'),
  ('e2e5ca03-0000-4000-8002-000000000005', 'e2e5ca03-0000-4000-8000-000000000001', 'B2', '靠窗', 2, 5, true, 'otwz0000000000000000000000000005'),
  ('e2e5ca03-0000-4000-8002-000000000006', 'e2e5ca03-0000-4000-8000-000000000001', 'V1', '包间', 10, 6, true, 'otwz0000000000000000000000000006')
ON CONFLICT (id) DO UPDATE SET
  name = EXCLUDED.name, area = EXCLUDED.area, seats = EXCLUDED.seats, sort = EXCLUDED.sort,
  is_active = EXCLUDED.is_active, qr_token = EXCLUDED.qr_token;

INSERT INTO staff (id, org_id, name, role, pin_salt, pin_hash, pin_iterations) VALUES
  ('e2e5ca03-0000-4000-8003-000000000001', 'e2e5ca03-0000-4000-8000-000000000001', '店长 Demo', 'MANAGER',
   'e2e5ca00e2e5ca00e2e5ca00e2e5ca00', 'de6528172d08e1fae0d3b7c1e5be5ceb895de7c06344b0020c002fb446d773e6', 100000),
  ('e2e5ca03-0000-4000-8003-000000000002', 'e2e5ca03-0000-4000-8000-000000000001', '服务员 Demo', 'CASHIER',
   'e2e5ca00e2e5ca00e2e5ca00e2e5ca00', '3e9797050219f10d9614c8a9a4daac3a9be9072bd824e390def4da45dec4cdda', 100000)
ON CONFLICT (id) DO UPDATE SET name = EXCLUDED.name, role = EXCLUDED.role, pin_salt = EXCLUDED.pin_salt,
  pin_hash = EXCLUDED.pin_hash, pin_iterations = EXCLUDED.pin_iterations, is_active = true;

-- ── 中东 ─────────────────────────────────────────────────────────────────────
INSERT INTO organizations (id, name, brand_name)
VALUES ('e2e5ca04-0000-4000-8000-000000000001', '测试 · Ourea · 渥太华演示（中东）', 'GoldSky Demo Grill')
ON CONFLICT (id) DO UPDATE SET name = EXCLUDED.name, brand_name = EXCLUDED.brand_name;

INSERT INTO locations (id, org_id, name, timezone)
VALUES ('e2e5ca04-0000-4000-8000-000000000002', 'e2e5ca04-0000-4000-8000-000000000001', 'Ottawa (demo)', 'America/Toronto')
ON CONFLICT (id) DO UPDATE SET name = EXCLUDED.name, timezone = EXCLUDED.timezone;

INSERT INTO products (id, org_id, vertical_type, name, price_cents, is_active, attributes) VALUES
  ('e2e5ca04-0000-4000-8001-000000000001', 'e2e5ca04-0000-4000-8000-000000000001', 'RETAIL', 'Chicken Shawarma Wrap', 1349, true, '{
     "category": "Wraps", "description": "Marinated chicken, garlic sauce, pickles and fries in pita.",
     "allergens": ["wheat"], "dietary": ["halal"],
     "name_i18n": {"zh": "鸡肉沙威玛卷", "fr": "Wrap shawarma au poulet", "ar": "لفافة شاورما دجاج"},
     "modifier_groups": [
       {"id":"sauce","name":"Sauces","max_select":2,"options":[
         {"id":"toum","name":"Garlic (toum)"},{"id":"tahini","name":"Tahini"},{"id":"hot","name":"Hot sauce"}]},
       {"id":"extra","name":"Extras","max_select":2,"options":[
         {"id":"cheese","name":"Cheese","price_cents":150},{"id":"meat","name":"Extra chicken","price_cents":350}]}]}'::jsonb),
  ('e2e5ca04-0000-4000-8001-000000000002', 'e2e5ca04-0000-4000-8000-000000000001', 'RETAIL', 'Beef Shawarma Plate', 1999, true, '{
     "category": "Plates", "description": "Beef shawarma over rice with salad, hummus, tahini and pita.",
     "allergens": ["wheat", "sesame"], "dietary": ["halal"],
     "name_i18n": {"zh": "牛肉沙威玛盘", "fr": "Assiette shawarma au bœuf", "ar": "صحن شاورما لحم"},
     "modifier_groups": [
       {"id":"base","name":"Base","required":true,"max_select":1,"options":[
         {"id":"rice","name":"Rice"},{"id":"fries","name":"Fries"},{"id":"salad","name":"Extra salad"}]}]}'::jsonb),
  ('e2e5ca04-0000-4000-8001-000000000003', 'e2e5ca04-0000-4000-8000-000000000001', 'RETAIL', 'Shish Taouk Plate', 1999, true, '{
     "category": "Plates", "description": "Grilled chicken skewers, rice, garlic sauce, salad and pita.",
     "allergens": ["wheat", "milk"], "dietary": ["halal"],
     "name_i18n": {"zh": "烤鸡肉串盘", "fr": "Assiette shish taouk", "ar": "صحن شيش طاووق"}}'::jsonb),
  ('e2e5ca04-0000-4000-8001-000000000004', 'e2e5ca04-0000-4000-8000-000000000001', 'RETAIL', 'Falafel Plate', 1599, true, '{
     "category": "Plates", "description": "Six falafel, hummus, tabbouleh, pickles and pita.",
     "allergens": ["wheat", "sesame"], "dietary": ["vegan", "vegetarian", "halal"],
     "name_i18n": {"zh": "炸鹰嘴豆丸子盘", "fr": "Assiette falafel", "ar": "صحن فلافل"}}'::jsonb),
  ('e2e5ca04-0000-4000-8001-000000000005', 'e2e5ca04-0000-4000-8000-000000000001', 'RETAIL', 'Mixed Grill (for 2)', 4599, true, '{
     "category": "Plates", "description": "Shish taouk, kafta and beef skewers with rice, salad, hummus and pita. Serves two.",
     "allergens": ["wheat", "sesame", "milk"], "dietary": ["halal"],
     "name_i18n": {"zh": "双人烤肉拼盘", "fr": "Grillades mixtes (pour 2)", "ar": "مشاوي مشكلة (لشخصين)"}}'::jsonb),
  ('e2e5ca04-0000-4000-8001-000000000006', 'e2e5ca04-0000-4000-8000-000000000001', 'RETAIL', 'Hummus', 899, true, '{
     "category": "Mezze", "description": "Chickpeas, tahini, lemon and olive oil, with pita.",
     "allergens": ["sesame", "wheat"], "dietary": ["vegan", "vegetarian", "halal"],
     "name_i18n": {"zh": "鹰嘴豆泥", "fr": "Houmous", "ar": "حمص"}}'::jsonb),
  ('e2e5ca04-0000-4000-8001-000000000007', 'e2e5ca04-0000-4000-8000-000000000001', 'RETAIL', 'Baba Ghanoush', 949, true, '{
     "category": "Mezze", "description": "Smoky roasted eggplant with tahini and lemon.",
     "allergens": ["sesame"], "dietary": ["vegan", "vegetarian", "gluten_free", "halal"],
     "name_i18n": {"zh": "烤茄子泥", "fr": "Baba ghanouj", "ar": "بابا غنوج"}}'::jsonb),
  ('e2e5ca04-0000-4000-8001-000000000008', 'e2e5ca04-0000-4000-8000-000000000001', 'RETAIL', 'Tabbouleh', 999, true, '{
     "category": "Mezze", "description": "Parsley, bulgur, tomato, mint, lemon.",
     "allergens": ["wheat"], "dietary": ["vegan", "vegetarian", "halal"],
     "name_i18n": {"zh": "塔布勒沙拉", "fr": "Taboulé", "ar": "تبولة"}}'::jsonb),
  ('e2e5ca04-0000-4000-8001-000000000009', 'e2e5ca04-0000-4000-8000-000000000001', 'RETAIL', 'Fattoush', 1049, true, '{
     "category": "Mezze", "description": "Garden salad with crispy pita and sumac dressing.",
     "allergens": ["wheat"], "dietary": ["vegan", "vegetarian", "halal"],
     "name_i18n": {"zh": "法图什沙拉", "fr": "Fattouche", "ar": "فتوش"}}'::jsonb),
  ('e2e5ca04-0000-4000-8001-000000000010', 'e2e5ca04-0000-4000-8000-000000000001', 'RETAIL', 'Lentil Soup', 699, true, '{
     "category": "Mezze", "description": "Red lentils, cumin and lemon.",
     "dietary": ["vegan", "vegetarian", "gluten_free", "halal"],
     "name_i18n": {"zh": "扁豆汤", "fr": "Soupe aux lentilles", "ar": "شوربة عدس"}}'::jsonb),
  ('e2e5ca04-0000-4000-8001-000000000011', 'e2e5ca04-0000-4000-8000-000000000001', 'RETAIL', 'Za''atar Manakish', 799, true, '{
     "category": "Bakery", "description": "Flatbread baked with za''atar and olive oil.",
     "allergens": ["wheat", "sesame"], "dietary": ["vegan", "vegetarian", "halal"],
     "name_i18n": {"zh": "百里香薄饼", "fr": "Manakish au za''atar", "ar": "منقوشة زعتر"}}'::jsonb),
  ('e2e5ca04-0000-4000-8001-000000000012', 'e2e5ca04-0000-4000-8000-000000000001', 'RETAIL', 'Baklava (3 pcs)', 699, true, '{
     "category": "Desserts", "description": "Filo, pistachio and syrup.",
     "allergens": ["wheat", "tree_nut", "milk"], "dietary": ["vegetarian", "halal"],
     "name_i18n": {"zh": "果仁千层酥（3块）", "fr": "Baklava (3 morceaux)", "ar": "بقلاوة (٣ قطع)"}}'::jsonb),
  ('e2e5ca04-0000-4000-8001-000000000013', 'e2e5ca04-0000-4000-8000-000000000001', 'RETAIL', 'Mint Lemonade', 499, true, '{
     "category": "Drinks", "dietary": ["vegan", "gluten_free", "halal"],
     "name_i18n": {"zh": "薄荷柠檬水", "fr": "Limonade à la menthe", "ar": "ليموناضة بالنعناع"}}'::jsonb)
ON CONFLICT (id) DO UPDATE SET
  org_id = EXCLUDED.org_id, vertical_type = EXCLUDED.vertical_type, name = EXCLUDED.name,
  price_cents = EXCLUDED.price_cents, is_active = EXCLUDED.is_active, attributes = EXCLUDED.attributes;

INSERT INTO dine.tables (id, org_id, name, area, seats, sort, is_active, qr_token) VALUES
  ('e2e5ca04-0000-4000-8002-000000000001', 'e2e5ca04-0000-4000-8000-000000000001', 'T1', 'Main', 4, 1, true, 'otwl0000000000000000000000000001'),
  ('e2e5ca04-0000-4000-8002-000000000002', 'e2e5ca04-0000-4000-8000-000000000001', 'T2', 'Main', 4, 2, true, 'otwl0000000000000000000000000002'),
  ('e2e5ca04-0000-4000-8002-000000000003', 'e2e5ca04-0000-4000-8000-000000000001', 'T3', 'Main', 4, 3, true, 'otwl0000000000000000000000000003'),
  ('e2e5ca04-0000-4000-8002-000000000004', 'e2e5ca04-0000-4000-8000-000000000001', 'W1', 'Window', 2, 4, true, 'otwl0000000000000000000000000004'),
  ('e2e5ca04-0000-4000-8002-000000000005', 'e2e5ca04-0000-4000-8000-000000000001', 'W2', 'Window', 2, 5, true, 'otwl0000000000000000000000000005'),
  ('e2e5ca04-0000-4000-8002-000000000006', 'e2e5ca04-0000-4000-8000-000000000001', 'F1', 'Family', 8, 6, true, 'otwl0000000000000000000000000006')
ON CONFLICT (id) DO UPDATE SET
  name = EXCLUDED.name, area = EXCLUDED.area, seats = EXCLUDED.seats, sort = EXCLUDED.sort,
  is_active = EXCLUDED.is_active, qr_token = EXCLUDED.qr_token;

INSERT INTO staff (id, org_id, name, role, pin_salt, pin_hash, pin_iterations) VALUES
  ('e2e5ca04-0000-4000-8003-000000000001', 'e2e5ca04-0000-4000-8000-000000000001', 'Demo Manager', 'MANAGER',
   'e2e5ca00e2e5ca00e2e5ca00e2e5ca00', 'de6528172d08e1fae0d3b7c1e5be5ceb895de7c06344b0020c002fb446d773e6', 100000),
  ('e2e5ca04-0000-4000-8003-000000000002', 'e2e5ca04-0000-4000-8000-000000000001', 'Demo Server', 'CASHIER',
   'e2e5ca00e2e5ca00e2e5ca00e2e5ca00', '3e9797050219f10d9614c8a9a4daac3a9be9072bd824e390def4da45dec4cdda', 100000)
ON CONFLICT (id) DO UPDATE SET name = EXCLUDED.name, role = EXCLUDED.role, pin_salt = EXCLUDED.pin_salt,
  pin_hash = EXCLUDED.pin_hash, pin_iterations = EXCLUDED.pin_iterations, is_active = true;

COMMIT;

-- One-key reset after a demo: clears both stores' table orders, carts, chats, calls and checks.
\if :{?reset}
BEGIN;
DELETE FROM dine.scan_cart_items WHERE org_id IN ('e2e5ca03-0000-4000-8000-000000000001', 'e2e5ca04-0000-4000-8000-000000000001');
DELETE FROM dine.scan_orders     WHERE org_id IN ('e2e5ca03-0000-4000-8000-000000000001', 'e2e5ca04-0000-4000-8000-000000000001');
DELETE FROM dine.scan_chats      WHERE org_id IN ('e2e5ca03-0000-4000-8000-000000000001', 'e2e5ca04-0000-4000-8000-000000000001');
DELETE FROM dine.service_calls   WHERE org_id IN ('e2e5ca03-0000-4000-8000-000000000001', 'e2e5ca04-0000-4000-8000-000000000001');
DELETE FROM dine.payments    WHERE check_id IN (SELECT id FROM dine.checks WHERE org_id IN ('e2e5ca03-0000-4000-8000-000000000001', 'e2e5ca04-0000-4000-8000-000000000001'));
DELETE FROM dine.check_items WHERE check_id IN (SELECT id FROM dine.checks WHERE org_id IN ('e2e5ca03-0000-4000-8000-000000000001', 'e2e5ca04-0000-4000-8000-000000000001'));
DELETE FROM dine.checks          WHERE org_id IN ('e2e5ca03-0000-4000-8000-000000000001', 'e2e5ca04-0000-4000-8000-000000000001');
COMMIT;
\endif

-- Teardown: as in seed-western.sql, for org e2e5ca03-... and e2e5ca04-....
