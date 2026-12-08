# GS-SSP 系统架构设计规格书 (System Architecture Specification)

> [!NOTE]
> **版本号说明**: 本文档实际由两条独立演进线合并而成（CMP/Supabase 后端的 RLS 修复线，与 Android HAL/产品线的架构演进线），两条线各自独立递增版本号，合并后出现了 `v2.23`/`v2.24`/`v2.27` 各被使用两次、且部分条目未按日期严格排序的情况（例如 `v2.27 (2026-08-20)` 实际是全文最新的一次修改，却排在 `v2.28 (2026-08-09)` 之后）。**版本号不是可靠的时间/依赖排序依据，请以每条目标题里的日期为准**；正文中散落的 `[v2.1]` 等内联标记同理，指的是该版本条目引入的变更，不代表这是当前最新状态。

### v2.71 (2026-12-07) — Aegis QR：手机扫码付款、无刷卡终端（设计）(Aegis QR Design)

*   **方向**（店主 2026-12-07）：对标 WeVend PayQR，做一款不用刷卡终端的低价产品：机器里装 ESP32 控制板、贴固定二维码，顾客手机付款（Nuvei 线上收款，不含 Interac），服务器确认后下发启动命令，控制板发脉冲；20 秒内没回报自动撤销。架构见 §25，草案与待定事项 `docs/qr_box_design.md`。
*   **名称**：**Aegis QR**（店主 2026-12-07 定），Aegis 系列的一员，已写入 CLAUDE.md。机器里那块硬件叫"Aegis QR 扫码盒"；技术标识沿用 `qrbox`（schema、函数、`vertical_type = 'QRBOX'`）。
*   **硬件 = EdgeNexus**（店主 2026-12-07 确认）：扫码盒用 GoldSky 自己的 EdgeNexus 网关（`C:\workspace\gs-EdgeNexus`，ESP32-S3 固件，§18），不另买继电器板、不从头写固件；固件加一个 Aegis QR 模式（§25.8）。
*   **第 1 期已做（2026-12-07）**：迁移 `2026-12-07_aegis_qr.sql` + `_abandoned.sql`（已应用）；`qrbox-pay` / `qrbox-pay-dmn` / `qrbox-link` / `qrbox-sweep`（已部署，pg_cron 每 10 秒）；顾客页 `web/ourea-scan` `?q=`（`QrApp.jsx`，四种语言）；模拟盒子 `tools/qrbox-sim`；Cael「Aegis QR」页（gs-ssp-cmp 310f58a）。验证：Nuvei 沙箱真付款 $2 → 盒子 0.3 秒回报已启动；盒子不回报 → 20 秒后 Nuvei 撤销（VOIDED），页面显示未扣款；顾客没付完就走 → 6 分钟后问 Nuvei、标为未付；21 项状态检查（`tools/qrbox-sim/state-test.sql`，全部回滚）通过。未做：EdgeNexus 固件（第 2 期）、Apple Pay / Google Pay（Simply Connect 目前只开 `cc_card`）。

### v2.70 (2026-11-17) — Uber Eats 订单进 Ourea：第 1–2 步连通与收单 (Uber Eats Marketplace Orders into Ourea, Steps 1–2)

*   **方向**（店主 2026-11-17）：先接 Uber Eats 外卖平台（顾客在 Uber Eats App 下单，订单进店里的 Ourea）；Uber Direct（Arke 配送单叫 Uber 骑手）以后再做。设计与分步见 `docs/uber_eats_design.md`，架构见 §23.4。
*   **第 1 步 连通（已通过）**：店主把 `UBER_CLIENT_ID` / `UBER_CLIENT_SECRET` 存为 Supabase 密钥（不经聊天）。沙盒令牌拿到（`eats.order eats.store`，30 天）。沙盒令牌域名是 `sandbox-login.uber.com`、接口域名 `test-api.uber.com`，与正式（`auth.uber.com` / `api.uber.com`）不能混用。`GET /v1/eats/stores` 回 200 但列表为空：测试门店只能由 Uber Integration Tech Support 开，申请已于 11-17 提交。检查函数 `ubereats-ping`（只用 service role key 调；可带 `probe` 做一次只读 GET，用来试通接口路径）。
*   **第 2 步 收单（已上线，等 Uber 真推送验证）**：迁移 `docs/migrations/2026-11-17_uber_eats_orders.sql`（已应用）；`ubereats-webhook`（已部署，verify_jwt 关，靠 `X-Uber-Signature` 签名）；共用代码 `supabase/functions/_shared/uber.ts`（令牌缓存、签名校验、Uber 订单 v1/v2 两种格式转成我们的格式，单元测试 `uber_test.ts`）。Ourea：Uber 单带「Uber Eats」标、厨房单抬头「UBER EATS」，暂不能在 Ourea 上接单 / 出餐（在 Uber 平板上做）。Cael 线上点餐页加「Uber Eats 订单接入」（系统管理员关联 Uber 门店号，看最近一次推送）。
*   **验证**：未签名 / 签名错 → 401；模拟单在 Scan E2E 店上走通：未关联门店不收、入库、重发与同单不同事件只收一次、单号不符拒收、取不到详情留给 Uber 重试、Ourea 看得到改不了、Arke 顾客页查不到、取消改 CANCELLED（全部回滚）。Arke 原有检查全部通过。
*   **下一步**：测试门店到后在 Cael 关联、在 Uber Dashboard 填 Webhook 地址、下真测试单；然后第 3 步（接单 / 拒单 / 出餐调 Uber 接口，Uber 确认了才算）、第 4 步菜单与售罄同步、第 5 步正式验收（另建 PRODUCTION 应用）。

### v2.69 (2026-11-17) — Arke 第 2 期：店家自己配送 (Arke Phase 2: the Store's Own Delivery)

*   **配送区按邮编前缀**（不接地图服务）：每家店在 Cael 开配送、填预计送达时间、配送费税率（默认 HST 13%），画配送区（`online.delivery_zones`：邮编前缀如 K2K / K2K1X，最长前缀优先；每区配送费、起送额）。顾客页选「自取 / 配送」，填地址后服务器报价（`online_delivery_quote`），下单时服务器重新定价：菜 + 配送费，两者都计税。
*   **配送单状态**：NEW → ACCEPTED（承诺送达时间）→ READY → OUT_FOR_DELIVERY（司机 = Ourea / Iris 上登录的员工）→ DELIVERED；送不到可「带回」（回到 READY，次数 +1，记原因）。单号自取 A<n>、配送 D<n>，同一个每日序号。已线上付款，**上门不收钱**；不写入 `public.delivery_orders`（那是 Iris 上门收款的单）。
*   **Ourea / Iris**：线上订单多一栏「配送中」，紫色配送标和地址框，接单可选 30–120 分钟；厨房单印「线上配送 DELIVERY」+ 地址电话；Iris 配送页新增「线上订单 · 已付款」区，司机在手机上出发 / 送达 / 带回。
*   **付款后邮件**：付款记住顾客邮箱和页面语言，`_shared/arke-mail.ts` 发四种语言的「订单已付款」邮件（含订单链接），后台发送、不影响付款。**目前 Edge Function 连 SMTP 超时**（很可能 587 端口被封），需改 465 或换 HTTP 邮件接口，待店主确认。
*   迁移 `docs/migrations/2026-11-17_arke_delivery.sql`（已应用）；`arke-pay` / `arke-pay-dmn` 已部署；Cael 线上点餐页「自家配送」卡片和订单列表的配送信息。验证：服务器检查 53/53 通过；沙盒配送单 D1 实付 $36.37（菜 $25.90 + 配送费 $3.99 + 税 $3.89 含配送费税 $0.52 + 小费 $2.59），终端身份走完接单 → 做好 → 出发 → 带回 → 再出发 → 送达，非法步骤都被拒。

### v2.68 (2026-11-17) — Cael 换上 glass-ui 外框 (Cael on glass-ui)

*   店主选择把 `glass-ui` 2.0.2 的视觉用在 Cael：颜色与字体变量（`src/glass/tokens.css`、`motion.css` 原样复制，`cael-glass.css` 是 Cael 自己的一层）、玻璃外框、Ctrl/Cmd+K 命令面板；内容页保持白色卡片（shadcn 变量映射到 glass 日间配色，Card = 卡片，Button = 胶囊按钮）。
*   外框用 React 重画（`GlassShell.tsx`，页面清单只在 `useNavGroups.ts` 一处），保留 react-router 和按权限分组；宽屏显示文字、中屏只显示图标（悬停展开）、手机底部玻璃标签栏 +「更多」；左栏可手动收成图标（记在 localStorage `cael.rail.collapsed`）。旧 `SimpleSidebar` / `MobileNav` 删除。
*   **Cael 只有日间模式**（店主：不需要夜间模式，以后也不做）。Arke 以后只借用颜色变量；Ourea Scan 桌边页和 Android 应用不动。详见 §24。

### v2.67 (2026-11-17) — Arke 自己的店铺页，手机和电脑分开布局 (Arke Storefront, Phone and Desktop Apart)

*   店主：Arke 页面不应再有扫码点餐的样子。`ArkeApp.jsx` 重写成店铺页：店铺卡（营业状态、今天营业时间、取餐时间、地址电话）、搜索、过敏筛选、分类；Arke 路由上用 `AK.shared` 覆盖共用文字，标题是店名，不出现小海狸。
*   **手机**：单栏、下划线分类标签、底部金色结账条、底部弹出层。**电脑（≥1024px）**：左栏搜索 / 过敏 / 分类，中间菜品网格，右侧购物车常开；结账是两栏对话框，订单页两栏。

### v2.66 (2026-11-16 ~ 11-17) — Arke 端到端试通 (Arke Tried End to End)

*   服务器检查脚本 `web/ourea-scan/scripts/arke-e2e.mjs`（店铺页、拒收的订单、服务器定价和税、订单页、对顾客关闭的接口、Nuvei 沙盒付款）。
*   Scan E2E 店上真走一遍（Nuvei 沙盒 + Ourea 模拟器）：A1 付款 → 接单 15 分钟（厨房单 A1 打出）→ 做好 → 取走；A2 到达横幅 + 桌台页角标；A3「售罄」拒单 → 付款作废，顾客页显示已退款。
*   由此修的：Ourea 深色外框上「线上订单」标题和已完成列表看不清；**顾客页关闭浏览器翻译**（Chrome 翻译会改写 React 的文字节点，金额和按钮不再更新）；Arke 页面上的小海狸画面署名「GoldSky Arke」。

### v2.65 (2026-11-16) — GoldSky Arke：线上点餐，第 1 期到店自取 (Arke Online Ordering, Phase 1: Pickup)

*   **新产品 Arke**（店主 2026-11-16 定名）：顾客用店铺链接在手机上点餐、线上付款、到店自取。设计与分期见 `docs/online_ordering_design.md`（2 期自家配送、3 期第三方配送、4 期券和会员）。
*   **复用 Ourea Scan 的代码**（店主选择）：同一个网页 `web/ourea-scan`，`?t=` 仍是桌边点餐（`TableApp.jsx`，行为不变），`?s=<链接名>` 是店铺页、`?o=<令牌>` 是订单页（`ArkeApp.jsx`，文字 `arke-i18n.js` 四种语言）。菜品卡和详情、搜索、过敏筛选、分类标签、小海狸画面（`shared.jsx`），Nuvei、小费、邮箱（`pay.jsx`），后端调用（`lib.js`）两边共用。线上暂不开小海狸点菜 / 讲菜（`scan-assistant` 只认桌码）。
*   **数据**：新 schema `online`（`stores` / `orders` / `payments`），迁移 `docs/migrations/2026-11-16_arke_online_orders.sql`。服务器按桌边点餐同一套规则定价（规格必须属于这道菜、必选项、税按税率汇总后四舍五入一次）。先下单（等待付款），**Nuvei 在服务器端确认付款后**订单才变成「新订单」、分到当天的取餐号（A1、A2……）、出现在店里；30 分钟没付款就过期。`online.payments` 是 Arke 自己的交易表，不写 `public.transactions`。
*   **付款**：`arke-pay`（open / confirm / cancel，订单令牌即凭证）、`arke-pay-dmn`（Nuvei 签名通知）、`arke-pay-refund`（只有已登录的店内终端，拒单后退款：未结算先作废，已结算退款），与桌边付款同一个 Nuvei 账户。
*   **Ourea 接单**（`feature/retail/arke`）：每 8 秒刷新，新订单在任何页面都有提示音和横幅，侧边栏购物袋图标显示待接单数量；新订单 / 准备中 / 待取餐三栏：接单选 10–60 分钟（自动打厨房单，抬头「线上自取 A12」+ 顾客名）、做好了、已取走、补打；「做不了」选原因（顾客看到的是英文）后自动退款。
*   **Cael**：设备 > 线上点餐（`OnlineOrdering.tsx`）：店铺链接和二维码（复制、打开、打印门口海报）、接单开关、链接名、准备时间、地址电话、公告、每天营业时间；没有 Nuvei 线上账户时提示；线上订单只读列表。
*   测试店：`tools/scan-e2e/seed-arke.sql` 把 Arke 开在 Scan E2E 测试店上（`?s=zz-scan-e2e`，Nuvei 沙盒）。

### v2.64 (2026-11-12) — Cael 优惠券：券号即序号、有效期、备注、发给 (Vouchers: Numbered Codes, Notes, Given To)

*   **券号 = 序号**：新券号是「本店顺序号（至少 4 位）+ 4 位随机」，存为 `0123K7MQ`（二维码里就是这个），显示为 `0123-K7MQ`；序号全店统一（不分面额、活动券和补偿券共用），1 万张起自动变 9 位。8 位不会被终端当成 6 位会员码；4 位随机约 92 万种，只能在终端上试，原有的「10 分钟错 10 次就拒绝」限制照旧。扫码 / 手输带横线、小写都认（`coupon_find_code`：先按原样找，旧券有带横线的，再去掉空格横线转大写）。终端不用改。
*   **没有批次**（店主）：生成时写一句备注（`coupons.note`，如「11 月开业传单」），按备注就能找回这一组；「发给」（`given_to` / `given_at` / `given_by_profile_id`，`cmp_give_coupons`，可多张一起，不要电话）记录给了谁。
*   **Cael 优惠券页**：一个列表 + 「生成券」（优惠、张数、有效期默认 3 个月、备注；设备 / 套餐 / 每张次数收在「限定」里），生成后显示号段并可直接打印；四种状态（可用 / 已用 / 过期 / 作废），搜索券号 / 序号 / 备注 / 发给，多选打印（A4 一页多张，`VoucherPrint`）、发给、作废、恢复；点开一行看完整经过（生成、发给、每次使用的时间和机器，`cmp_coupon_uses`）。
*   迁移 `docs/migrations/2026-11-12_coupon_serials.sql`（已应用，旧券按生成顺序补了序号）。

### v2.63 (2026-11-09) — Ourea Scan：西餐店与 Kanata 土耳其烤肉店场景测试 (Western Grill and Kanata Kebab Scenarios)

*   两家场景测试店（`tools/scan-e2e/seed-western.sql`、`seed-kebab.sql`，ZZ 前缀、通用菜单），西餐店跑小海狸各项能力，土耳其店跑全流程（扫码 → 配菜 → 一句话点菜 → 够不够 → 自动进厨房 → 厨房单 → 呼叫 → 账单 → Ourea 现金结账）。修了 7 处，详见 §17.12。迁移 `2026-11-09_scan_party_size.sql`（已应用）。

### v2.62 (2026-11-08) — Ourea Scan：一个小海狸（点菜和提问合一）(One Beaver)

*   点菜和提问不再是两个小海狸：同一个窗口（大话筒 + 一张卡片，店主选的形式），`scan-assistant` 新动作 `chat` 先判断点菜 / 提问 / 两者都有，再交给已测好的点菜、问答提示词。原问答对话框（Guide.jsx）删除。详见 §17.11。

### v2.61 (2026-11-08) — Ourea Scan：法语、阿拉伯语（从右到左）、小海狸讲解菜品 (French, Arabic RTL, Dish Explanations)

*   页面语言 中文 / English / Français / العربية（`src/i18n.js`），阿拉伯语整页从右到左；菜品页「小海狸，这道菜是什么？」按页面语言讲解并按菜 + 语言缓存（`dine.dish_notes`，迁移 `2026-11-08_scan_dish_notes.sql`，已应用）。详见 §17.10。

### v2.60 (2026-11-08) — 店主能看到顾客问了什么 (What Customers Ask, for the Owner)

*   顾客问小海狸的每条记录带上类型、涉及的菜、菜单上没有的东西；小海狸（Apex）新工具 `guest_questions` 和两种提醒 `guest_missing` / `guest_diet`。迁移 `2026-11-08_scan_guest_asks.sql`（已应用）。详见 §17.9。

### v2.59 (2026-11-08) — Ourea Scan：这桌的菜单、点够不点多 (Table Picks, Enough-not-too-much)

*   入口页选填「几位、能吃辣吗」；菜单顶部「小海狸为你们 4 位配的」；购物车「小海狸看看够不够」（够了 / 还差一点 / 有点多）。`scan-assistant` 新动作 `plan`（已部署）。详见 §17.8。

### v2.58 (2026-11-08) — Ourea Scan：扫码单默认直接进厨房；一句话点菜与 AI 卡片 (Straight to Kitchen, One-Sentence Ordering)

*   扫码单默认直接进厨房（迁移 `docs/migrations/2026-11-08_scan_auto_kitchen_on.sql`，已应用），店家仍可在 Ourea 关掉；顾客手机上是「已提交 → 正在送厨房 → 已送厨房」。
*   一句话点菜：`scan-assistant` 新动作 `order`，把顾客一句话变成菜单里真实的菜，在小海狸的 AI 卡片上确认后才进购物车。详见 §17.7。`scan-assistant` 已部署（2026-11-08，Groq gpt-oss-120b）；真实句子测过：中文拆分「两碗、一碗不要葱」= 1+1、英文选项（mild + egg）、阿拉伯语、法语、售罄与菜单外的菜、「饺子和喝的」给候选。

### v2.58 (2026-11-08) — Ourea Scan：扫码单默认直接进厨房；一句话点菜与 AI 卡片 (Straight to Kitchen, One-Sentence Ordering)

*   扫码单默认直接进厨房（迁移 `docs/migrations/2026-11-08_scan_auto_kitchen_on.sql`，已应用），店家仍可在 Ourea 关掉；顾客手机上是「已提交 → 正在送厨房 → 已送厨房」。
*   一句话点菜：`scan-assistant` 新动作 `order`，把顾客一句话变成菜单里真实的菜，在小海狸的 AI 卡片上确认后才进购物车。详见 §17.7。`scan-assistant` 已部署（2026-11-08，Groq gpt-oss-120b）；真实句子测过：中文拆分「两碗、一碗不要葱」= 1+1、英文选项（mild + egg）、阿拉伯语、法语、售罄与菜单外的菜、「饺子和喝的」给候选。

### v2.57 (2026-11-08) — Ourea Scan 整桌一起点 (Table Ordering, Chowbus-style)

*   点餐模式改成「一桌一张单」：入口页、整桌点单页、整桌共享购物车、整桌「已点」标记；每家店可选扫码单直接进厨房。详见 §17.6。
*   迁移 `docs/migrations/2026-11-08_scan_table_cart.sql`（已应用）：`dine.settings`、`dine.scan_cart_items`、`dine.tables.scan_cart_rev`、`dine.scan_orders.guest_name`；顾客 `scan_cart` / `scan_cart_add` / `scan_cart_set` / `scan_cart_clear` / `scan_submit_cart` / `scan_table_orders`，终端 `dine_settings` / `dine_set_scan_auto_kitchen`。
*   Cael 菜品照片改存 `ad-media/<门店ID>/dish-photos/`（存储策略要求第一层是门店 ID，否则只有系统管理员能传）。

### v2.56 (2026-11-08) — Ourea Scan 第二版：GoldSky 品牌、小海狸、菜单导航、呼叫服务员、菜品照片 (Ourea Scan v2)

*   参考 Chowbus 扫码点餐（2026-11-08 实地看过一家店），借鉴其菜单导航与呼叫服务员，保留并放大我们自己的：店员确认、服务端定价、AI 小海狸、诚实状态。详见 §17.5。
*   迁移 `docs/migrations/2026-11-08_scan_calls_brand.sql`（已应用）：新表 `dine.service_calls`；`scan_call_waiter` / `scan_call_state` / `scan_cancel_call`（顾客）、`dine_service_calls` / `dine_ack_call`（终端）；`dine_floor` 增加 `service_calls`；`scan_menu` 增加门店 logo、菜品照片与译名。
*   顺带：删掉本文第 17/18 节中一段重复错位的内容。

### v2.55 (2026-11-06) — Aegis Flex 独立业务类型 FLEX (Flex Vertical)

*   `products` / `devices` 的 `vertical_type` CHECK 加 `FLEX`；`device_set_vertical` 接受 FLEX，Aegis Flex 启动时上报（与 `app_version` 一起，二者始终说的是同一个 app）。迁移 `docs/migrations/2026-11-06_flex_vertical.sql`。
*   Flex 只卖门店的 FLEX 商品；Cael 商品编辑新增「合作方机器 (FLEX)」：货道号（本店 FLEX 内唯一）、每份数量（`attributes.quantity`）、格子画面（`attributes.art`：商品图片 / 柴火动画）。
*   测试模拟器的货道列表改读 FLEX 商品；跑过 Flex 的门店，其 VEND 商品复制一份 FLEX（VEND 原行留给 Aegis Vend），并补进最新发布的配置。
*   解决的问题：Flex 与 Wash 共用 255 时，`app_version` 被写成 Flex 版本而 `vertical_type` 仍是 WASH，Cael 发布「刷卡 + 扫码」被 `guard_qr_payment_mode` 拒绝。

### v2.54 (2026-11-05) — 自助支付能力澄清（WizarPOS 正式答复）+ Aegis Flex + Cael 测试模拟器 + MDB 会话结束方式 (Unattended Payment Limits Confirmed, Aegis Flex, Shared Test Simulator, MDB Session End)

*   新增 **§20**：PAYWizard 自助版（UnAttend）+ Nuvei 的真实能力——**只有撤销（Reversal），没有 Void / Refund**；撤销只对预授权和消费有效，预授权完成后不可撤销；Interac 预授权 2 小时有效，部分完成后余额 7–10 天才释放；Nuvei 不支持 Deferred（离线刷卡）。附 255 实测记录与运营规则。
*   新增 **§21**：Aegis Flex（`app/aegis-flex`）——终端收钱、合作方控制器出货（首个线索 Outdoor Vend 柴火机，InHand EC3320）：局域网 HTTP 接口、SALE / PREAUTH 两种收款方式、按套餐售罄、远程设置控制器、远程撤销、保存支付程序完整返回。
*   新增 **§22**：Cael 公共测试模拟器（Ops → 测试模拟器，`testsim` schema）——以后所有"机器那一侧"的测试都在这里操作，付款始终是真的。
*   **§19 修正**（WizarPOS 第三次答复，2026-11-05）：正常结束会话由售货机发 SESSION COMPLETE、板子自动回 END SESSION，终端出货成功 / 失败后不再发 VEND_CANCEL；Begin Session 不带金额；释放预授权在 AuthVoid 被拒后改用撤销（Reversal）。§19.6 待确认项更新。

### v2.53 (2026-11-03) — Aegis Vend：MDB 售货机流程成文 + 终端选货展示模式 (Aegis Vend MDB Flow Documented, Showcase Sale Mode)

*   新增 **§19**：开机准备、先刷卡 / 先选货两种流程、异常处理（不出货就不收钱）、记账与重启恢复、待现场确认项。
*   新增销售模式「终端选货（展示）」（§19.7）：6 宫格带货道号、可滑动；真实授权后立即撤销，不扣款；Cael 产品新增行业「售货机 (VEND)」与货道号（`attributes.slot`）。
*   §11.2 的 MDB 条目已过时（"应答未经验证"），以 §19 为准。

### v2.52 (2026-10-14) — 优惠与小费 (Discounts & Customer-Chosen Tips)

设计稿：https://claude.ai/artifact/B4cXVxmX1HRKfHdRcxo34q

*   **优惠**：先单品后整单（整单优惠按金额比例分摊到各行，最大余数法），税按优惠后价格算（`core/data` `Pricing`）。门店预设在 Cael「目录 › 优惠」（`discount_presets`，`docs/migrations/2026-10-14_discounts.sql`），终端随目录同步并缓存（`DiscountPresetRepository`）。店员手输优惠超过 10% 或 $10、或预设标了「需要经理」，要经理 PIN；手输必须选原因。记录：`transactions.discount_cents/discounts`（含原因、批准人）、`transaction_items.discount_cents`（含整单分摊）。Ourea 已接入；Iris 还没有优惠入口；会员卡支付路径不带优惠。
*   **小费由顾客选**（加拿大通行做法）：15% / 18% / 20%，按**税前、优惠后**金额算，每项下面显示金额；税前不满 $10 时改为 $1 / $2 / $3；可自定义（$ 或 %，上限为订单金额与 $20 取大）。为了让少给或不给不尴尬：文案中性（"Tip (optional)"），"No tip" 与其他选项同样大小，不预选，没有倒计时，选完后的画面对任何小费都一样，店员屏只显示「顾客正在选择小费」，不显示选了多少。计算在 `core/common` `Tipping`（有单测），界面是共享的 `core/ui` `CustomerTipPanel`。
*   **Ourea + Ourea Eye**：Ourea 发 `DisplayTip`（经 Eye 队列，保证在购物车更新之后），然后不断发 `TipStatus`；Eye 会把每个 `TipStatus` 最多挂 9 秒，顾客一点就立即回复，所以不是每秒轮询。店员取消 → `CancelTip`，Eye 回到购物车。Eye 不在、是旧版本（`DisplayTip` 没回 `"Tip":"READY"`）、或连续 3 次无应答 → Ourea 改在本机弹同一个面板（`CustomerTipDialog`，提示把屏幕转向顾客）；店员也可以点「改在本机选择」。Eye 的购物车现在也显示优惠行。
*   **Iris**：员工把设备交给顾客，全屏显示同一个面板；分单付款时每一份按自己那部分算小费。
*   零售模式默认不问小费（Settings 开关不变）。
*   顺带修复：重启后恢复的购物车没算上整单优惠（结账会按原价收）；同一购物车「返回订单」后再结账，交易记录丢了优惠；Iris 在桌单付款时取消小费，下一笔柜台单会被记到那张桌单上。

### v2.51 (2026-10-13 ~ 10-14) — 设备身份与门店归属收紧、终端换店、堂食双终端联动修复 (Device Identity, Store Moves, Dine-In Multi-Terminal Fixes)

本条目汇总 10-13 至 10-14 的架构调整。表结构与 RPC 细节以 `docs/database_design.md` v3.1（§1、§5、§6.1）为准，这里只记架构层面的决定和原因。

*   **设备身份（安全）**：`sync_device_identity` 以前只凭序列号（SN）就把匿名会话绑定为该终端——知道 SN（印在机身上，模拟器还是固定的 `unknown`）的任何人都能冒充终端，读该门店的员工 PIN 哈希、菜单、桌台，并以终端身份写交易。现改为**首次绑定发放设备密钥（TOFU）**：设备第一次连上时服务端生成随机密钥返回给终端保存，之后绑定必须出示；只存 SHA-256（`device_secrets`，任何 API 角色不可读）。终端代码 09-18 起就会发送/保存密钥，所以**现场设备无需升级**。被拒次数记在设备上，Cael 显示；重装或清数据的终端由系统管理员在 Cael 重置身份（同时解绑该设备的所有会话）。剩余缺口：尚未登记的 SN 可被任何人抢先注册认领，要彻底封堵需改为管理员预登记设备。
*   **`devices` 表写权限（安全）**：原 RLS 策略 `USING (true)` 且列授权包含 `org_id`、`acquirer_account_id`、`is_active`、`payment_test_enabled`——持有公开 key（扫码点餐网页里就有）即可把任意终端挪到别的门店、改其收单账户。现在 `anon` 无任何权限；终端只能读写**自己那一行**的自报字段（版本、状态、在线时间、锁定状态）；门店/位置/收单只能经 `cmp_assign_device` / `cmp_set_device_acquirer`（系统管理员）修改。已用公开 key 实测各类改写全部被拒，终端注册与心跳不受影响。
*   **终端换店（Cael 自由切换）**：Cael「商户 → 资产清单 → 划拨设备」可选任意设备（含其他门店的）。**设备有交易记录时拒绝跨店移动**——`transactions` 没有自己的 `org_id`，报表按 `devices.org_id` 归属，挪设备会把全部历史营业额一起挪走；根本解法是交易落单时记门店，随 `sales.*` 规划。移动时同步改 `device_auth_map`（门店范围的数据立即切换）、清空旧店收单账户、下发 `SYNC_CONFIG`、写审计日志。Ourea / Iris 每分钟自查身份，发现换店即清员工缓存并弹窗请店员「重新载入」（清购物车、拉新店菜单、回 PIN 登录）——不自动重启，避免打断付款。Ourea Eye 与 Aegis 系列暂无此检测。
*   **堂食：扫码单只在 Ourea 上处理**：Cael 的堂食「现场」页改为只读（看桌台、未结桌单、待处理扫码单）。原 Cael「批准」只是给订单打标记、仍需店内终端接单出票：有 Ourea 的店与终端上的「接受」重复，没有 Ourea 的店（第三方收银机）又走不通。第三方收银机对接另行设计，等有真实需求时再做。
*   **堂食双终端联动（Iris 手持 + Ourea 收银，同一门店）**：Q2 真机 + Ourea 模拟器实测发现并修复三个问题——① 只有桌台图在 4 秒轮询，**已打开的桌单不刷新**：另一台加的菜看不到，按旧金额收款会少收（已改为桌台图与桌单页都刷新）；② Iris 的共享菜单列表不看库存，**售罄菜能送进厨房**（列表置灰 + `dine_send_items` 服务端拒绝 `sold_out`，与扫码点餐规则一致）；③ 另一台抢先操作时提示显示原始错误码（如 `order_accepted`），已改为中英文说明。并发由数据库裁决：同一扫码单只能被接一次，同一桌同时开台进入同一张桌单。
*   **扫码点餐整条流程**补成独立章节：§17。
*   **测试工具**：`tools/scan-e2e/`——独立测试门店（菜单含加料/售罄/0% 税、桌台、测试员工）、服务端 32 项自动检查（顾客匿名 RPC）、假厨房打印机（ESC/POS 9100，解码 GBK 小票）、模拟器换店脚本。测试数据分界：Eagleson Coin Wash 自终端激活起是真实门店数据（交易数据显示约为 10-07，待确认；255 为开发测试机），其余组织均为测试数据。
*   **数据清理**：删除 49 台 7–9 月的旧模拟设备（`MOCK_SN_*` 等）及其 257 笔模拟交易，删除前已导出备份（`C:\workspace\backups\2026-10-14_mock_devices\`）。
*   **验证**：迁移均已在生产库执行并实测；Cael 切换门店（成功与拒绝两条路径）在 cael.si-sky.com 实测；终端换店、身份重置、联动场景在 Ourea 模拟器与 WizarPOS Q2 真机实测。**未覆盖**：跨终端分摊付款（Q2 付一部分、Ourea 付剩余）、真实网络厨打、Ourea Eye 换店。

### v2.50 (2026-09-23) — 打通 CMP→终端的品牌信息（Logo/商户名/欢迎语）字段名不匹配 bug (Branding Pipeline Field-Name Mismatch Fixed)

排查商户在终端上"看到自己品牌"这条链路时发现：`gs-ssp-cmp` 的 `ConfigPricingManager`（Branding 标签页）一直在往 `app_configurations.branding` 发布 `{logoUrl, themeColor, announcement}`（驼峰命名，`announcement` 这个字段名 Kotlin 侧压根没有），而终端 `core/data`'s `Branding` 数据类期待的是 `{logo_url, brand_name, primary_color_hex}`（下划线命名）——`kotlinx.serialization` 默认精确匹配 key，不做驼峰/下划线转换，所以商户不管怎么在 CMP 上传 logo、改欢迎语、点发布，终端侧的反序列化全部静默回落到默认值，从未真正生效过。

*   **CMP 侧**（`ConfigPricingManager.tsx`）：`handlePublish()` 的 payload key 改成跟 Kotlin 完全一致的下划线命名；新增"商户名称"输入框（之前只有 logo/主题色/公示文本三个字段，没有名称，`brand_name` 永远吃不到真实值）；新增 `deviceService.getLatestConfig(orgId)`，打开页面时用组织已发布的真实配置预填表单，而不是硬编码占位符——不然改一个字段发布就会把其它已经生效的品牌信息静默覆盖回占位符。
*   **Kotlin 侧**：`Branding` 加 `welcome_message: String?` 字段（对应 CMP 的"Kiosk 公示文本"，此前完全没有承接的字段）；`BrandingManager` 新增 `applyWelcomeText()`，按 `welcome_message` → `"Welcome to {brand_name}"` → 调用方自带的静态默认文案三级降级；接入 `feature/wash`（`tv_title`，跟已有的 `applyLogo` 挂在同一个配置加载点）。
*   **已知仍未覆盖，留作后续**：`app/iris`/`app/ourea`（有人值守柜台收银场景）完全没有调用 `BrandingManager`，一直显示写死的 GoldSky logo/主题——这两个 Compose 界面该把品牌信息放哪个具体位置（结账页头部？空闲页？）是产品设计问题，这次没有擅自加。另外 `organizations.logo_url`（真实存在于生产库、但 `docs/supabase_full_schema.sql` 没记录的一列，经 `OrganizationManagement.tsx`——仅 SYS_ADMIN 可见——写入）跟 `app_configurations.branding.logo_url`（本条目实际打通的这条链路）是两个互不同步的独立字段，尚未收敛成单一数据源，也是后续要做的事。
*   **验证**：`gs-ssp-cmp` 用 `tsconfig.app.json`（不是根 `tsconfig.json`，那个不检查任何东西）typecheck 通过，除了一个已知的、跟本次改动无关的预置类型 bug（`update_device_alias` 不在生成的 RPC 类型联合里）。Android 侧 `core/ui`/`core/data`/`feature/wash` 编译通过，`assembleDebug`+`testDebugUnitTest` 保持绿色。**未做端到端真实发布验证**（需要真的在 CMP 点发布、设备收到 `SYNC_CONFIG` 后拉取新配置、肉眼确认 `tv_title` 显示出了商户自定义的欢迎语）。

### v2.49 (2026-08-29) — 补上 vip_cards 缺失的 tier 列：PLATINUM/GOLD 折扣逻辑第一次真正有数据可用 (vip_cards.tier Column Added — Discount Logic Finally Has Data)

紧接 v2.48。上一条目顺手发现的缺口——`vip_cards` 表根本没有 `tier` 列，`feature/wash`/`app/ourea` 里的 PLATINUM/GOLD 阶梯折扣分支永远拿到 Kotlin 侧的默认值 "REGULAR"，折扣从来没真正生效过——这次正式修。

*   **`docs/supabase_full_schema.sql`**：`vip_cards` 加了 `ALTER TABLE ... ADD COLUMN IF NOT EXISTS tier TEXT NOT NULL DEFAULT 'REGULAR' CHECK (tier IN ('REGULAR', 'GOLD', 'PLATINUM'))`——约束值和 `feature/wash`/`app/ourea` 里 `when(card.tier)` 分支已经在判断的三个值完全对应，不是新编的。
*   **v2.48 刚加的 `get_vip_card_by_uid` RPC 同步更新**：`SELECT` 语句加了 `tier`，返回的 JSON 里也加了 `tier` 字段——单纯加表字段不会让 API 自动返回它，两边必须一起改，不然列加了但读不到，等于白加。
*   **`VipRepository.kt`**：`GetVipCardResult` 加 `tier: String? = null`，`getVipCard()` 的映射把 `decoded.tier ?: "REGULAR"` 传进 `VipCard` 构造函数——之前这个字段完全没被传，永远吃 `VipCard.tier` 自己的默认值，就算数据库真的返回了 tier 也会被忽略。
*   **验证**：全仓库 `assembleDebug`+`testDebugUnitTest` 保持绿色。**没有真实 VIP 卡数据可以端到端验证折扣是否真的生效**——RPC 改动依赖用户执行下面这段 SQL，之后需要一张真实的 `tier='PLATINUM'` 或 `'GOLD'` 卡才能看到折扣分支第一次被走到。

### v2.48 (2026-08-29) — aegis-wash 综合排查 + vip_cards 的 RLS 缺口用 RPC（不是照抄 products/devices 那条 anon 策略）修复 (VIP Card RLS Gap Fixed via RPC, Not a Blanket Policy)

紧接 v2.47。用户要求综合分析 `aegis-wash` 还有什么需要完善，排查发现三个问题（`vip_cards` 的 org-scoped RLS 缺口、`hardwareVendor` 硬编码死在 "PAX" 导致 WizarPOS/IDTECH 注册形同虚设、`feature/wash` 零单元测试覆盖），用户确认先修第一个。

*   **一开始的判断需要自我纠正**：最初类比 v2.32/v2.34 给 `products`/`devices` 加的"匿名设备可读"策略，以为 `vip_cards` 能照抄同样的修法。**动手前发现这个类比不成立**：`vip_cards` 存的是具体客户的余额，不是公开商品目录；RLS 是行级别的，没法表达"只有按 card_uid/qr_code 查询时才可见"——只要某个策略让一行"可见"，一个不带过滤条件、直接查全表的客户端一样能读到，等于给任何持有内置匿名 key 的设备开了读取**全平台所有商户 VIP 客户余额**的口子，比 products 目录暴露的风险级别高得多。
*   **改用了仓库里 `deductBalance` 早就在用的同一套模式**：`VipRepository.getVipCard()`/`resolveCardUidByQrCode()` 从直接查表（`postgrest["vip_cards"].select{...}`）改成调用两个新的 `SECURITY DEFINER` RPC——`get_vip_card_by_uid(p_card_uid)`/`resolve_vip_card_uid_by_qr(p_qr_code)`，只接受具体的 uid/二维码参数、只返回那一条匹配记录，不需要在表级开放任何 SELECT 权限。`GRANT EXECUTE ... TO authenticated`（不给 `anon`）——照抄的是 `redeem_coupon` 那条更新、更精确的约定（注释原文："由于走到这里之前 App 早就完成匿名登录了"），不是 `deduct_vip_balance` 当初可能过度防御性地同时给了 `anon` 的旧约定。
*   **顺手发现一个相关但没有在本次修的问题**：`deduct_vip_balance` 本身其实完全没检查调用方设备的 org 是否匹配卡片的 org——任何认证过的设备理论上只要猜到/拿到别的商户的 `card_uid` 就能扣别人的余额。这是这个 RPC 一直就有的缺口，不是这次改动引入的，也不在"给 VIP 查询补 RLS"这个任务范围内，先记下来，不在这次顺手改，避免在同一个改动里引入没被要求的行为变化。
*   **另一个顺手发现、同样没动**：`vip_cards` 表 schema 里根本没有 `tier` 列（`card_uid`/`org_id`/`balance_cents`/`is_active`/`created_at` + 后来加的 `qr_code`/`display_card_number`/`cardholder_name`/`mobile_phone`/`card_expiration_date`），但 Kotlin 的 `VipCard.tier` 有默认值 `"REGULAR"`。这意味着 `feature/wash`/`app/ourea` 里那套 PLATINUM/GOLD 阶梯折扣逻辑（`when(card.tier) { "PLATINUM" -> 0.85; "GOLD" -> 0.90 }`）**实际上永远走不到折扣分支**，因为服务端根本不返回 tier，Kotlin 侧永远拿到默认值 "REGULAR"。这是一个真实的功能缺口，但和这次的 RLS 修复是两件事，没有顺手改。
*   **`docs/supabase_full_schema.sql` 同步更新**（该文件自己声明是"唯一真相来源"）：把两个新 RPC 加进了 `deduct_vip_balance` 后面。**该文件顶部原本就有 DESTRUCTIVE FULL RESET 的警告——完整重新执行这个文件会清空所有表**，所以只把两段新增的 `CREATE FUNCTION`/`REVOKE`/`GRANT` 单独摘出来交给用户执行，不是让用户重新跑整个 schema 文件。
*   **验证**：全仓库 `assembleDebug`+`testDebugUnitTest` 保持绿色，现有的 `VipRepositoryTest`（只测 `classifyDeductResult` 纯函数）不受影响。**没有真实 VIP 卡数据可以端到端验证**——RPC 本身没在真实 Supabase 项目里跑过，需要用户执行 SQL 后再验证。

### v2.47 (2026-08-29) — WizarPOS VIP 拍卡从"永久挂起的空实现"补成真实 Mifare 读卡 (WizarPOS VIP Card Detection Implemented, Was a Silent Hang)

紧接 v2.46 同一天。用户问"WizarPOS 对 VIP card tap 是怎么实现的"，查代码发现 `WizarPosPaymentProvider.startCardDetection()` 原来是：

```kotlin
override fun startCardDetection(amountInCents: Int, callback: IPaymentProvider.PaymentCallback) {
    callback.onProgress("READY")
}
```

只回调一次 `onProgress("READY")`，之后永远不会调 `onCardDetected`/`onSuccess`/`onFailure`——界面会**永久卡住**，没有超时也没有报错，比 PAX 当时的 NeptuneLite stub（好歹有 3 秒 mock fallback）和 ID TECH 的立即成功空实现（有文档注释说明"这个 reader 不做 NFC 识别"）都差。用户随即确认"WizarPOS 已经明确支持 Mifare 刷卡"，于是当场实现：

*   **真实 API 来源**：在本次会话早些时候为了查 D3 Accessory Agent 协议下载的 `D22_Q3_PaymentDemo_20241231.zip`（WizarPOS 官方 EMV Demo）里，`cloudposInterface/ContactlessCardImpl.java` 就是官方自己对接非接触式读卡的示例：
    ```java
    device = (RFCardReaderDevice) POSTerminal.getInstance(ct).getDevice("cloudpos.device.rfcardreader");
    device.open();
    ```
    用 `javap` 反编译 `libs/wizarpos/cloudpos_sdk.aar` 确认了 `com.cloudpos.rfcardreader.RFCardReaderDevice`/`RFCardReaderOperationResult`/`com.cloudpos.card.Card` 的真实方法签名——`RFCardReaderDevice` 声明了 `MODE_MIFARE` 常量、`waitForCardPresent(timeout): RFCardReaderOperationResult`（自带超时的阻塞调用，不需要像 PAX 那样手写轮询循环）、`Card.getID(): ByteArray`（UID）、`Device.cancelRequest()`（真正可以中断阻塞调用，不是 fire-and-forget 的 `Job.cancel()`）。
*   **实现**：`startCardDetection` 走 `POSTerminal.getDevice(POSTerminal.DEVICE_NAME_RF_CARD_READER)` 拿到设备（复用官方 Demo 确认过的基础无参 `open()`，没有用 `RFCardReaderDevice` 自己声明的 `open(mode, param)` 重载——后者的参数含义在拿到的资料里没有实际用例佐证，不猜），`waitForCardPresent(30000)` 拿结果，`resultCode == OperationResult.SUCCESS` 时读 `getCard().getID()` 转成十六进制 UID 字符串；`stopCardDetection` 改成真的调 `device.cancelRequest()`，不再是空函数。Mock 判断统一成 `HardwareConfig.isMock`，和刚改完的 PAX 那条一致。
*   **验证**：全仓库 `assembleDebug`+`testDebugUnitTest` 保持绿色。**同样没有真实 WizarPOS 硬件可以在这个环境里验证**——依据是反编译确认的真实方法签名 + WizarPOS 官方 Demo 的对照用法，`open(mode, param)` 重载的两个参数具体该传什么值目前没有实例可查，所以选择了官方 Demo 里实际用过的、更简单的无参 `open()`，没有编造参数含义。等拿到真机后，PAX 和 WizarPOS 这两条 VIP 拍卡实现应该一起优先验证。

### v2.46 (2026-08-29) — PAX VIP 拍卡从 NeptuneLite stub 切换到 POSLink 自带的真实 PiccManager (VIP Card Detection Now Uses Real POSLink API, Not a Stub)

紧接 v2.45 同一天。v2.45 分析确认"NeptuneLite 唯一剩余真实用途是 VIP 拍卡识别"之后，进一步在项目里已有的 PAX 官方资料（`temp_pax_demo/POSLinkDemo` 的 `MifareActivity.java` 示例 + `temp_pax_semi` 文档）里找到了不需要 NeptuneLite 的真实替代方案，用户确认后直接实现：

*   **改动**：`PaxPaymentProvider.startCardDetection()`/`stopCardDetection()` 从 `dalProvider: () -> IDAL?`（NeptuneLite DAL，本仓库没有真实 AAR，纯 stub）切换成 `com.pax.poslink.peripheries.PiccManager`——**这个类真实存在于项目已经在用的 `libs/pax/PAX_POSLinkAndroid_20260202.aar` 里**，用 `javap` 反编译确认过方法签名（`PiccManager.getInstance(context).open()/detect(DetectMode)/close()`，`CardInfo.getSerialInfo(): byte[]` 就是卡 UID），和 PAX 官方 POSLink Demo App 里 `MifareActivity.java` 的用法完全一致。零新增依赖，不需要再等 PAX 给 NeptuneLite AAR。
*   **Mock 判断从"`dal == null`"改成直接查 `HardwareConfig.isMock`**——更准确地反映真实的 mock/真机开关（之前 `dal` 是否为 null 取决于 `PaxHardwareProvider.init()` 里一堆初始化逻辑，现在直接对齐仓库里其他地方都在用的同一个标志位）。`PaxPaymentProvider` 构造函数因此不再需要 `dalProvider` 参数，`PaxHardwareProvider.getPaymentProvider()` 调用点同步简化。
*   **唯一的能力限制**：这个 AAR 版本的 `PiccManager.DetectMode` 只有 `ONLY_M`（Mifare），没有 NeptuneLite 那种覆盖 ISO14443 A/B 全类型的 `ALL` 模式——对 VIP 会员卡场景足够（银行卡走 `startSale` 的 `PaymentRequest` 路径，不受影响），如果以后要支持非 Mifare 的会员卡介质需要重新评估。
*   **一个真实的踩坑记录，供以后参考**：改动过程中遇到一次编译失败（"Unclosed comment"/"Missing '}'"/"Class not abstract"三个报错同时出现，看起来毫不相关）——根因是 **Kotlin 的块注释 `/* */` 支持嵌套**（和 Java/C 不一样），KDoc 注释正文里写了"`com/pax/**`"这样的说明文字，其中"`pax/**`"字面上包含"`/*`"，被解析成嵌套注释的开始，导致后面唯一的"`*/`"提前闭合了内层注释、外层注释一路开到文件末尾，把整个 `startCardDetection` 方法都吞进了注释里。以后在 Kotlin doc 注释里提到路径/通配符（`foo/**`、`bar/*.kt` 这类）要避免连续出现"`/*`"。
*   **验证**：全仓库 `assembleDebug`+`testDebugUnitTest` 保持绿色。**没有真实 PAX IM30/IM25 硬件可以在这个环境里做真机验证**——这条改动的正确性依据是反编译确认的真实方法签名 + PAX 官方 Demo 的对照用法，不是真机拍卡测试过；后续拿到真机后应该优先验证这一条。

### v2.45 (2026-08-29) — PAX 官方工单回复确认 IM30/IM25 支付走 POSLink 是正确路径；NeptuneLite 唯一剩余真实用途是 VIP 拍卡识别 (PAX Support Confirms POSLink Path, Narrows NeptuneLite Gap)

用户转发了 PAX Technology 支持工单（`[3822-1] Request for NeptuneLite/IDAL SDK & MDB Extension Library for PAX IM25 & IM30`）里 Ming-Hung Yu 的官方回复：IM30/IM25 上做卡支付**不需要 NeptuneLite SDK**，官方支持的路径是"PAX semi-integration"——终端上跑 BroadPOS（PCI 认证的支付 App，商户凭证走 PAXSTORE 配置），应用侧用 POSLink 库发 SALE/AUTH/VOID/结算等请求给 BroadPOS，NeptuneLite 用不上。

*   **对照代码确认**：`PaxPaymentProvider.kt` 的 `startSale`/`voidTransaction`/`refundTransaction`/`closeBatch` 已经全部走 `com.pax.poslink.PosLink`（`libs/pax/PAX_POSLinkAndroid_20260202.aar`，真实 AAR，不是 stub），和 PAX 官方描述的路径完全一致——**这次回复确认的是现有实现方式本来就是对的，不需要改代码**。
*   **顺手核对了原工单里同时问到的 MDB Extension Library**：`PaxMdbProvider.kt`/`PaxGpioProvider.kt` 走的是另一个已经是真实库的 SDK——`libs/pax/UptApi_V1.02.jar`（`pax.util.MDBManager`/`DigitalIOManager`，2022 年编译，`jar tf` 确认真实 class 文件，不是 stub）——不是 NeptuneLite，这部分请求早就有真实库覆盖了，PAX 这次回复没提到但不代表没解决。
*   **缩小后的真实缺口**：`core/hardware/src/main/java/com/pax/**` 那批 NeptuneLite/IDAL 手写 stub（`com.pax.dal.*`），全仓库唯一的真实用途是 `PaxPaymentProvider.startCardDetection()` 里的 `dal.picc`——**读取拍卡 UID 用于 VIP 会员识别，不是走支付的那条路径**。核对了 `UptApi_V1.02.jar` 的 class 列表，里面没有任何 PICC/NFC/card 相关类，无法替代 NeptuneLite 覆盖这个功能。也就是说：真机上 PAX 终端的 VIP 拍卡识别目前还是假的（`dal == null` 时的 mock fallback 在跑），这是唯一还没解决、且这次工单回复没有涉及的缺口——但和支付本身无关，不涉及资金安全，优先级明显低于支付路径。

### v2.44 (2026-08-28) — 准生产加固第一轮：QR/会员卡支付真机验证 + 全面代码复盘，5 个真实 bug 修复 (Pre-Production Hardening Round 1)

紧接 v2.43。用户要求"继续完善，达到准生产的状态"。先查了 build.gradle/AndroidManifest，确认"没有 release 签名/ProGuard 配置、`IS_MOCK` 硬编码 true"是 `app/iris` 也一样的仓库级约定，不是 Ourea 单独的事，没有擅自改——这类决策留给用户定。范围收窄到用户确认的四项：真机跑通 QR/会员卡支付、补代码复盘、支付中断状态加固、补单元测试；用户全选，本轮先做了前两项。

*   **QR/会员卡真机验证**：QR 支付走了真实 Supabase Edge Function（`QrPaymentRepository` 不受 `IS_MOCK` 影响），二维码真实生成、取消流程测过。会员卡输入未知码走了真实网络请求，正确返回"Member code not recognized"、购物车不受影响、无崩溃。
*   **`/code-review high --fix` 复盘了本次会话新增/改动的全部文件**（`app/ourea` 的 MainActivity.kt/OureaScreens.kt，`feature/retail` 的 RetailViewModel.kt/RetailRepository.kt，`core/data` 的 Product.kt/LocalDatabase.kt），发现并自动修复 5 个真实 bug，1 个明确跳过：
    1.  **QR 取消后交易记录永久卡在 PENDING**——测试时我自己手动发现的同一个问题，复盘也独立找到了。修复：取消时先把 `TransactionRepository` 状态更新成 `CANCELLED` 再杀掉轮询协程。真机验证：logcat 确认 `Payment status updated to CANCELLED for OUR-QR-...`。
    2.  **挂单用 `Map<productId, qty>` 编码购物车，同商品不同 modifier 的两行会互相覆盖、modifier 本身也丢失**——比 v2.40 自己以为的"只是没解码"更深一层的问题。修复为 `List<ParkedCartLine>`（含 modifierIds），resume 时按 id 查回真实 `ProductModifier` 对象。
    3.  **Cash 键盘的上限检查判断的是乘法之前的值**——`receivedCents < 100_000_00` 这个判断在旧值上做，下一位数字敲进去之后新值可能一口气冲到近 10 倍上限。真机验证：连点 12 次"9"，修复后金额精确停在 `$99,999.99`，不再失控。
    4.  **会员折扣支付：小票/记录里的 subtotal/tax/tip 是折扣前原价，但 amount 是折扣后总价，三者加起来对不上实收金额**——影响对账和小票可信度。修复为 subtotal/tax 都乘上同一个 `discountFactor`，tip 取余数，保证三项之和精确等于 `finalTotal`。
    5.  **`RetailRepository.syncWithCloud` 只会 upsert，云端下架/删除的商品永远不会从本地缓存清掉**——发现于复盘，不是本次新写的代码，但直接影响刚上线的 Products 页面是否可信。修复：`ProductDao` 加 `deleteAll()`，同步改成同一事务内先清空再插入，真正做到"以云端为准"，顺手去掉了旧代码里一个多余的 `runBlocking`（DAO 方法本来就不是 suspend）。
    *   **明确跳过、没有动**：员工 PIN 硬编码 `"1234"`——`app/iris/MainActivity.kt:133` 一模一样的写法，修复需要一套真实的"设备/员工配置的 PIN"来源，目前整个仓库都没有，属于功能新增而不是这次复盘该顺手改的 bug，只做了记录。
*   **验证**：全仓库 `assembleDebug`+`testDebugUnitTest` 保持绿色（`app/iris` 一并确认没被连累）；Cash 上限修复和 QR 取消修复都在真机上专门复测过，其余三处改动确认编译通过、逻辑走查合理，未逐一在真机上单独复现原始 bug 场景（会员折扣需要真实 VIP 卡数据，挂单 modifier 场景需要商品带 modifier_groups，产品清理需要真的在 CMP 侧改一次商品——目前仓库里都还没有这些条件）。
*   **仍未做（用户选了但本轮没轮到）**：给今晚新写的纯函数补单元测试；支付进行中界面状态从 `remember{}` 提升到可存活配置变更/进程回收的存储方式。

### v2.43 (2026-08-28) — Ourea 新增只读的商品/库存浏览界面（不碰权限模型）(Read-Only Products/Inventory Screen)

紧接 v2.42，次日。用户要求"继续完善界面的产品和库存管理"。动手前先查了 `docs/supabase_full_schema.sql` 里 `products` 表的 RLS：INSERT/UPDATE 只对带 `catalog.manage` 权限的 `authenticated`（真人 CMP 登录）开放，Ourea 设备是匿名认证，完全没有写权限——而且顺手查了 `gs-ssp-cmp` 全仓库，发现虽然 `catalog.manage` 这个权限键早就定义好了，**CMP 那边至今也没有任何产品管理页面**，是真正的空白。把这个发现摆出来，问用户新增/编辑/删除到底该建在 Ourea 还是 CMP，用户选择：**Ourea 这边先做只读的分类浏览 + 库存展示，不碰权限模型**，新建/编辑留给 CMP 以后再做。

*   **`Product.stockQty`**：和 v2.40 的 `category` 走同一套模式——`public.products` 没有专门的库存列，`stock_qty` 挂在 `attributes` JSONB 里，只读派生属性。`null` 表示"这个商品没有跟踪库存"，和真实的 `0`（真的没货了）严格区分，不能把两者混为一谈。
*   **`ProductEntity` 同步补了 `stockQty: Int?` 列，`@Database` 版本号 5→6**（`fallbackToDestructiveMigration()` 已经配置好，纯本地缓存表，版本跳变只是清空重建，不是真正的迁移，风险可忽略）——`RetailRepository.toModel()`/`toEntity()` 双向把 `category` 和 `stock_qty` 一起从/向 `attributes` 打包，冷启动先读本地缓存时库存显示不会跟云端同步之间出现闪烁式的短暂丢失。
*   **UI**：
    *   `OureaStockBadge`——0 件红色"Out of Stock"，≤5 件金色"Low: N left"（阈值 5 是随手定的合理默认值，不是 WizarPOS/CMP 给的规范），其余灰色"N in stock"；`stockQty == null` 时完全不显示徽章（不编造库存数字）。
    *   现有结账页 `ProductCard` 加了库存徽章，库存为 0 时整卡半透明、加入购物车按钮禁用。
    *   `ProductCard.onAdd` 从必填参数改成可空（默认 `null`）——新的只读场景传 `null` 时完全不渲染"+"按钮，而不是渲染一个点了没反应的假按钮。
    *   新增 `OureaProductsScreen`（侧边栏新图标，`Icons.Default.Inventory2`，位置在购物车和交易记录之间）：标题栏统计"N products · N low stock · N out of stock"，复用已有的搜索框和 `OureaCategoryRail`（v2.40 已建），网格用只读版 `ProductCard`（`onAdd=null`）。
*   **验证**：全仓库 `assembleDebug`+`testDebugUnitTest` 保持绿色（`core/data`/`feature/retail` 都改了，确认没连累 `app/iris`）；模拟器真机截图确认 Products 页正确显示全部 7 个商品（含之前被遮挡看不清名字的第 7 个——`GoldSky Tote Bag $18.00`，现在确认了），无分类/无库存数据时优雅降级（不显示分类栏、不显示库存徽章），和结账页表现一致。库存徽章的三种状态（缺货/低库存/正常）尚未用真实数据真机验证——给了用户一段 SQL（合并写入 `attributes.stock_qty`，不改表结构）用于测试，跑完后需要重启 app 才会同步显示。

### v2.42 (2026-08-27) — Master 端不需要 WizarPOS 自家硬件：客户现有 Android 双屏一体机走标准 USB Host 模式即可外接 Q3 mini (Master Role Not Vendor-Locked — Unconfirmed Source)

紧接 v2.41，同一晚。用户表示"如果用客户现有的 Android 双屏一体机做 Master（走标准 USB Host 模式），外接 Q3 mini 作为 Slave，这样也支持"——回应的正是 v2.41 提出的追问清单里最关键的第 1 条（Master 端是否必须是 WizarPOS 自家的 D22/D3）。

**这条结论的信息来源尚未确认（是 WizarPOS 官方回复，还是用户自己的判断/计划，已经追问用户，待补充）**——记录在这里，但先按"未最终确认"处理，不要在此基础上直接写死采购决策或代码实现，等来源确认后再补充这条记录的置信度。

*   **如果属实，采购/硬件策略层面的意义**：不需要专门采购 WizarPOS 的 D3——可以用客户现有的、或者任意第三方 OEM 的 Android 双屏一体机作为 Master（Ourea 跑在上面），只需要单独采购 WizarPOS 的 Q3 mini 作为外接的 Slave 读卡终端，通过标准 Android USB Host 模式对接，不必依赖 v2.41 提到的、疑似 WizarPOS 自家固件专属的 `persist.wp.usbchannel` 系统属性设置流程。这与用户最早的猜测（"随便 OEM 一个双屏机，外接一个 Q3 就可以称为自己的产品"）方向一致。
*   **v2.41 清单里其余三条仍然完全未确认**，不因这一条而放松：真实生产支付 App 包名/组件、VOID/REFUND 的 `TransType` 编号、AuthCode 字段位置——这些仍然需要 WizarPOS 直接确认，`D3UsbPaymentProvider.kt` 仍然保持原样（显式失败，不猜协议）。

### v2.41 (2026-08-27) — D3 集成协议找到真实一手来源，架构结论被推翻：D3/D22 是 Master，Q3(mini) 是 Slave (Real Protocol Found — Master/Slave Roles Reversed)

紧接 v2.40，同一晚。用户提供了 WizarPOS CloudPOS SDK gitbook 的一个具体页面链接（`faq/usb-serial-port/accessory-agent-service-d22-q3`），顺着这个页面找到了三份一手资料：gitbook 页面本身、`AccessoryConnectAgentusermanual.pdf`（官方用户手册，PDF 用 `pdftotext -layout` 成功提取全文，不再是 v2.36 记录的"WebFetch 解析不了"）、以及最关键的 `D22_Q3_PaymentDemo_20241231.zip`（官方支付 Demo 源码，含 `EMVSample`——跑在 Q3 上的完整 EMV 支付 App，和 `PaymentReouterClinet_D22_EMVSample`——跑在 D22 上的支付路由客户端）。此外还核对了 `datasheet-D3.pdf`（用户提供于 `C:\goldsky\合作伙伴资料\wizarPOS`）与 `datasheet-Q3 UPT.pdf`，发现两份资料页上"Integration options: Semi-integration.../All-in-one..."那段文案完全相同——这是 WizarPOS 全系产品线的通用营销文案，不能反推 D3 具体走哪种模式，之前误以为是 D3 专属特性。

*   **推翻此前假设（v2.37/v2.36）：不是"Ourea 主机 USB 外接 D3 读卡器"，而是 D3/D22 = Master（默认），Q3(mini) = Slave（默认）**——gitbook 页面和官方 Demo 的 README 都明确写了角色定义。D3 自带 15.6 寸大屏 + 内置打印机（`datasheet-D3.pdf` 已确认），这个硬件形态本来就更适合当"主机"而不是"外接读卡配件"，现在协议角色定义也印证了这一点。用户之前转述的"计算机主机和 D3 读卡机"这个说法，正确的映射应该是：**D3 本身就是那台"计算机主机"，Q3mini 才是外接的"读卡机"**。
*   **真实协议（来自官方 Demo 源码，不是转述）**：
    *   桥接服务：两台设备都装 `AccessoryConnectionAgent.apk`，包名 `com.smartpos.accessoryagent`，Service 类 `com.smartpos.accessoryagent.service.RemoteAccessoryApiService`，AIDL 接口 `IRemoteAccessoryApi`，有 `remoteIntent(json)` 和 `remoteIntentType(type, json)` 两个方法（官方支付 Demo 实际用的是后者，`type="broadcast"`）。
    *   Master→Slave（发起 Sale）：`remoteIntentType("broadcast", json)`，`json` 里 `packageName="com.smartpos.emvsample"`、`className="com.smartpos.emvsample.receiver.Receiver"`、`action="PAY_REQUEST"`、`putExtra.AidlData={"TransType":1,"TransAmount":"000000012300"}`（12 位补零字符串，单位分，`"000000012300"`=$123.00，代码原注释确认）。
    *   Slave→Master（交易结果）：同样走 `remoteIntentType("broadcast",...)`，`action="PAY_RESPONSE"`，Master 侧注册一个 `BroadcastReceiver` 接收，`putExtra.AidlData` 这次是**已经 `toString()` 过的 JSON 字符串**（请求方向传的是嵌套 JSON 对象，响应方向传的是字符串——两个方向不对称，照抄官方 Demo 各自的写法，不要假设两边格式一致），内容为 `{"RespCode":"00|FF","RespMsg":"Approved|Failed","TransResult":true|false,"TransAmount":<分>,"TransDate":...,"TransTime":...,"Trace":...}`。
    *   开机配置：两台设备都装 `SetUsb.apk`，设置系统属性 `persist.wp.usbchannel=1`，重启；USB 连接后，只接一台 Q3 时自动配对，接多台时开机弹窗选择。
*   **仍然没有搞清楚、明确不去猜的三件事**：
    1.  `com.smartpos.emvsample` 是官方 Demo 自己的包名，**不能假设真机上实际部署的支付 App 就是这个包名/组件**——这一点必须问 WizarPOS 确认，Demo 仅供参考实现模式。
    2.  **VOID/REFUND 在官方 Demo 里根本没实现**——`Receiver.java` 原文注释就写着"Need to unpack the Json and call different transactions with different transType(sale/Void/Refund/....) Now this sample always call Sale transaction"，连 WizarPOS 自己的示例代码都留了空白。`TransType` 目前只确认 `1`=Sale，VOID/REFUND 的编号未知，**不编造**。
    3.  响应报文里没有看到 AuthCode 字段（只有 `Trace`，大概率对应现有代码里的 `refNum`），小票打印需不需要授权码要另外问。
*   **不影响本次不改代码**：`D3UsbPaymentProvider.kt` 保持原样（显式失败），本条目只是记录找到的真实一手协议来源，供下一步实现前先向 WizarPOS 核实上述三点。资料存档在 `%TEMP%\claude\...\scratchpad\wizarpos_accessory\`（本机临时目录，非仓库内，未提交）。

### v2.40 (2026-08-27) — 客户演示前紧急功能补强：Dashboard 重做 + 挂单/取单真机跑通（修复取单的真实 bug）+ 购物车加减按钮 + 商品分类筛选 (Pre-Demo Feature Push)

紧接 v2.39，同一天晚上。用户次日要给客户演示 Ourea，反馈"功能还是比较单一"，参考小红书 Posly 截图（`C:\goldsky\Requirment\Ourea`）按优先级补了四项，全部在模拟器（1920x1200，比之前验证用的 1280x720 大得多）上真机走通：

*   **Dashboard 重做**（最高优先级）：新增 `OureaDashboardScreen`（`app/ourea` 自己的，不是改共享的 `feature/apex` `InsightsScreen`——那个 app/iris 还在用，不动）。今日收入/今日订单/客单价三张统计卡 + 最近订单列表，数据全部来自 `TransactionRepository.getAllLocal()`（`TransactionHistoryScreen` 用的同一份真实本地订单历史），没有任何写死的示例数据——全新设备显示全 0 和空列表。真机验证：跑一笔 Cash 支付后，Dashboard 正确显示 `$4.13`/`1`/`$4.13` 和一条状态为绿色"Paid"的最近订单行。
*   **挂单/取单**：`RetailViewModel.parkCurrentOrder`/`resumeOrder` 后端逻辑其实早就写好了（`ParkedOrderEntity`/`ParkedOrderDao` 都在），但从来没人接到 UI 上。接入过程中**发现一个真 bug**：`resumeOrder()` 只会删除挂单记录、清空购物车，从来没有把 `cartJson` 解码回购物车——"取单"实际上等于把挂起的商品永久丢弃。已修复（解码 `Map<String, Int>`，按 `RetailRepository.catalog` 查回 `Product` 后逐个 `addItem`；引用了目录里已不存在商品时跳过并记警告，不崩溃）。真机验证：挂起"Croissant x2 ($7.50)"→购物车清空、Cart 标题旁出现"Held (1)"→点开弹窗显示"Quick Order $7.50"→点击后购物车正确恢复出 Croissant x2。
*   **购物车 +/- 数量按钮**：原来每行只有一个删除(X)按钮，点一下减1（不直观）。改成 `-`/数量/`+` 三段式（复用已有的 `RetailViewModel.addItem`/`removeItem`，没有新后端逻辑），数量为1时"-"退化成删除图标。
*   **商品分类筛选（右侧分类栏）**：`public.products` 表本身没有 `category` 列（见 `docs/supabase_full_schema.sql`），比照该表已有的"`attributes` JSONB 放硬件专属字段"的既有模式，把 `category` 也放进 `attributes` 而不是加迁移。`Product.category` 是从 `attributes["category"]` 派生的只读属性；`RetailRepository`/`ProductEntity` 两边的 `toModel()`/`toEntity()` 都做了双向映射，保证冷启动先读本地缓存时分类也不丢。**写生产库这一步被 auto-mode 权限分类器拦下了（连只读 SELECT 都拦了）——没有绕过，把现成的 SQL（对 6 个已知演示商品的 `attributes` 做 JSONB 合并更新，不改表结构）交给用户自己在 Supabase SQL Editor 里跑**。UI 侧已验证：没有任何商品带 `category` 时分类栏完全不渲染（不会出现只有"All"一个选项的空壳栏），行为和之前一致，不影响还没跑 SQL 的当下；用户跑完 SQL 并重启 app 后应该就能看到真实分类。
*   **全仓库验证**：每一项改完都单独 `assembleDebug`+`testDebugUnitTest` 保持绿色（`resumeOrder`/`Product.category` 都改在共享模块 `feature/retail`/`core/data`，专门确认了 `app/iris` 没被影响）。四项功能里前三项已经在模拟器上完整走通截图确认；分类筛选的 UI 逻辑走查+空态验证过，真实分类数据渲染效果要等用户跑完 SQL 后再一起确认。

### v2.39 (2026-08-27) — Ourea 支付确认页三个"非功能性"按钮（Cash/QR/Member Card）接入真实后端逻辑 + 两个真机验证发现的布局溢出 bug 修复 (Payment Buttons Wired + Layout Overflow Fixes)

紧接 v2.38，同一天完善。v2.33 记录过"参考截图里的 cash/QR/member-card 支付按钮，本仓库没有对应后端逻辑，故意不做成假按钮"——本次把这三个方法接上已经存在、别处验证过的真实后端，不再是占位：

*   **Cash**：新增 `OureaCashDialog`（数字键盘输入实收现金，实时算找零/差额，Confirm 在实收 < 应收时禁用）+ `MainActivity.triggerCashPayment`。现金没有网关/硬件往返，staff 是在确认"钱已经收到"，所以直接落 `payment_status=PAID`（不同于卡/QR 那种先 PENDING 再翻 PAID 的模式），`payment_method="CASH"`。
*   **QR**：新增 `OureaQrPaymentDialog`（展示 `QrUtils.generateQrCode` 生成的二维码，等待中可取消）+ `MainActivity.startQrPayment`，复用 `QrPaymentRepository`（`feature/wash` 的 kiosk 扫码支付已经在用的同一个 Supabase-backed session/poll 实现，不是客户端假计时器）。取消会 `Job.cancel()` 真正中断轮询。
*   **Member Card**：新增 `OureaMemberDialog`（人工输入/条码枪当键盘输入 6 位会员码，2026-09-20 由 12 位缩短而来，格式校验通过 `VipRepository.resolveCardUidByQrCode` 期望的同一个正则才允许提交）+ `MainActivity.triggerVipPayment`，PLATINUM/GOLD 阶梯折扣逻辑照抄 `feature/wash` 的 `initVipPayment`（应用在购物车总额上，wash 那边是应用在单一价格上）。用手动输入码而不是 NFC 感应，是因为 Ourea 现有硬件 provider 都是刷卡支付终端、不是会员卡 NFC 读卡器，也没有接扫码枪硬件。
*   `OureaPaymentUiState.Success` 从 `authCode: String` 改成通用 `message: String`（cash/QR/member 的成功提示不是一个授权码），四条支付路径在各自的最终提示文案里说明各自结果（找零金额/折扣是否命中等）。
*   **真机验证过程中发现两个真实布局 bug，均已修复**（不是猜的，是模拟器截图直接看到的）：
    1.  支付确认页四个按钮原来用 `.width(280.dp)`/`.width(133.dp)` 固定宽度：在这个 app 实际的横屏分辨率下，左侧 `weight(1f)` 那一栏实际测得的宽度远小于 320dp（侧边栏 + 340dp 的 Bill Details 面板吃掉了大部分宽度），固定宽度按钮溢出到列外，被后画的 Bill Details 面板整个挡住、完全不可见/不可点（QR Code 按钮、Member Card 文字、Back to Order 按钮当时都是这样）。改为 `fillMaxWidth()` + 外层 `widthIn(max = 320.dp)` 解决；两个按钮一行并排也放不下文字（"QR Code"/"Cash" 换行后被固定高度裁切），最终改成四个按钮全部纵向堆叠、`verticalScroll` 兜底。
    2.  `OureaCashDialog`/`OureaQrPaymentDialog` 内容纵向总高度超出这台设备实际可用屏幕高度：没有 `verticalScroll` 时，数字键盘第 3/4 行（含 Confirm/取消按钮）直接超出物理屏幕边界，既看不见也点不到。三个新弹窗的 `Column` 都补了 `verticalScroll(rememberScrollState())`。
*   **验证**：全仓库 `assembleDebug`+`testDebugUnitTest` 保持绿色；在模拟器上真机走通了完整 Cash 支付链路——输入 $5.00 收款、界面正确算出找零 $0.87、`TransactionRepository` 本地落库 `payment_method=CASH`/`payment_status=PAID`（`Local stub created: OUR-CASH-...` + `MOCK: Transaction recorded`）、`ReceiptPrinterManager` 按预期方式优雅失败（模拟器没有真实打印机，同卡支付路径在这个环境下的既有行为一致，不是新问题）、成功弹窗 "Cash received. Change due: $0.87" 正确显示、购物车正确清空。QR/Member 两条路径代码走查与 Cash 同构、编译通过，但受限于测试当时模拟器性能极差（Input dispatching 超时触发多次系统级 ANR 弹窗，与本次改动无关，是环境问题），未能在本次会话里完整真机跑通，留作后续验证项。

### v2.38 (2026-08-27) — Ourea 侧边栏内跳转页面主题一致性修复 (Insights Theming + Real Bug Fix)

紧接 v2.37，继续完善 Ourea 界面。检查侧边栏能跳转到的几个复用页面（Insights/Transactions/Settings）在深色主题下的实际表现：

*   **`SettingsScreen` 本来就是对的**：全程用 `MaterialTheme.colorScheme.*`，深色主题下渲染正常（金色标签、金色按钮、正确的输入框），不用改。
*   **`TransactionHistoryScreen` 用 Material3 `ListItem`**，自带正确的主题色处理，不用改。
*   **`InsightsScreen`（`feature/apex`）发现一个真 bug，不只是配色不统一**：`Revenue: $0.00`/`Transactions: 0` 两行文字之前没有显式指定颜色，在 `app/iris` 的浅色默认主题下凑巧能看见，但在 `app/ourea` 的深色主题下变成了近黑底近黑字，几乎不可读。修复：显式指定 `MaterialTheme.colorScheme.onBackground`。标题颜色此前硬编码为一个和任何主题都无关的固定蓝色 `GoldSkyBlue(#007AFF)`，**没有直接把它换成主题色**（这会连带改变 `app/iris` 现在的样子，这次没有被要求碰 iris），而是加了个 `titleColor: Color = GoldSkyBlue` 参数，`app/iris` 的调用点不用改、行为不变，`app/ourea` 显式传 `OureaGold`。
*   **验证**：模拟器截图确认——`Insights` 标题正确显示金色，两行数字文字清晰可读；`Settings` 页面确认原本就正常。全仓库 `assembleDebug`（含 `app/iris`，确认默认参数没有破坏它）+`testDebugUnitTest` 保持绿色。

### v2.37 (2026-08-27) — D3 集成架构进一步澄清：Ourea 作为 USB Host 接外置读卡终端，非同机部署 (D3 Is External-Over-USB, Not Co-Located — Scaffold Only)

紧接 v2.36，同一天内对 D3 的定位又做了一轮澄清，**推翻了 v2.36"不需要改代码"的结论**。

*   **v2.36 当时的假设**：D3 和 Q3mini 一样，App 装在 D3 终端自己身上、进程内调用同一台设备的支付硬件——按这个假设，现有 `WizarPosPaymentProvider`（本地 socket 127.0.0.1:6666）理论上不用改。
*   **用户后续澄清推翻了这个假设**：实际场景是"计算机主机和 D3 读卡机"——即 **Ourea（大屏桌面 POS）作为 USB Host，去控制一台通过 USB 线外接的、物理上独立的 D3 终端**，不是同一台设备。这是和现有所有硬件集成（PAX/ID TECH/WizarPOS Q3mini，全部是"App 和支付硬件同机、进程内/本地 socket 调用"）完全不同的接入方式——USB 设备枚举、权限申请、连接生命周期、报文协议都不一样，`WizarPosPaymentProvider` 那套代码不适用。
*   **协议细节仍然没有可靠来源**：用户之前转述的"D3 用 PAYWizard AIDL 接口 + Default 连接模式（对比 Q3 的 USB Accessory 模式）"这段文字，和项目里已有的、基于官方协议 PDF 写成并真机验证过的 `docs/wizarpos_upt_integration_spec.md`（Q3mini 走本地 socket，未提及 AIDL 或 USB Accessory 模式）直接矛盾，且转述文字的原始来源一直没有确认（可能是另一个 AI 读 PDF 生成的转述，不是原文）。支付协议报文格式编错是会真的连不上设备甚至处理错真实金额的，不能靠猜。
*   **这次只搭了空壳**：新建 `app/ourea/src/main/java/com/goldsky/ssp/ourea/D3UsbPaymentProvider.kt`，实现 `IPaymentProvider` 接口（和 PAX/IDTECH/WizarPOS 用同一套抽象，方便以后接进 `PaymentProviderFactory`），每个方法体目前都是显式失败（`onFailure(..., isHardwareFault = true)`），没有编造任何 USB 报文格式；`AndroidManifest.xml` 加了 `android.hardware.usb.host` 的 `<uses-feature>` 声明（`required="false"`）。**没有注册进任何 Factory，没有接进 UI**——纯占位，等拿到真实协议文档（D3/D22 对应的、类似 Q3mini 那份"慧银支付应用集成协议"的原始 PDF）再补实现。
*   **验证**：`:app:ourea:assembleDebug` 通过，全仓库构建保持绿色。

### v2.36 (2026-08-27) — WizarPOS "D3 Smart ECR" 澄清：不是新协议，是同一 SDK 下的另一款硬件 (D3 Scoped, No Code Change Needed)

用户要求"把 wizarpos smart erc 集成进来"，并给了 WizarPOS 官方 CloudPOS SDK 文档站的链接。逐页翻查 + 站内搜索后确认：**"Smart ECR" 不是一种集成模式/协议，是 WizarPOS 硬件产品线里的一个具体型号——"D3(Smart ECR)"**，和 Q1/Q2/Q3/Q3mini/Q3PRO/D22/Unattended POS 等并列在同一份 POS_Specs 页面里，用的是同一套 CloudPOS SDK。

*   **结论：现有 WizarPOS 集成理论上不需要改代码就能对接 D3**。`WizarPosHardwareProvider`（`core/hardware`）用的是 CloudPOS SDK 的 `POSTerminal.getInstance(context)`，不针对具体型号；实际收单走的 `WizarPosPaymentProvider`/`WizarPosSocketClient`（P3 本地 Socket 协议，`127.0.0.1:6666` 连同一台设备上跑的 PAYWizard 伴生 App）同样是型号无关的——这套本来就是为了对接 WizarPOS 全系列终端设计的，不是写死给 Q3mini 用的。已在 `WizarPosHardwareProvider.kt` 类注释里明确记录这一点，避免以后有人误以为这套代码是 Q3mini 专属。
*   **和 D3 无关、真正 Q3mini/UPT 专属的部分**：`WizarPosGpioProvider`/`WizarPosMdbProvider`（继电器控制、MDB 总线，vending 无人值守场景用的外设）。D3 作为收银台配套刷卡终端预期不会用到这两个，但代码本身没有限制，真有对应硬件也能调。
*   **没做、也做不了的部分**：D3 的官方 PDF 规格书（`D3_Classic_White(Android_11).pdf`）没法用现有工具解析（WebFetch 处理不了这份 PDF 的二进制内容，本地也没装 PDF 渲染工具），所以 D3 具体外设配置（有没有扫码枪、打印机等）没有确认；手头也没有真实 D3 设备，无法做真机联调。**这两项都需要用户后续补上**——要么找到可读的规格书文本，要么等有真机后再验证。

### v2.35 (2026-08-27) — products 表同一类被掩盖的 RLS 缺口修复 + Ourea 全链路真机验证 (Products RLS Gap Fixed, Full E2E Verified)

紧接 v2.34，同一天完善。目标是把 Ourea 的加购物车→结账→支付这条链路在模拟器里跑通验证，而不是只看界面截图。

*   **又踩到一个和 v2.32（devices 表）一模一样的坑**：`products` 表上 `authenticated` 角色唯一的 SELECT 策略（"Devices can see own org products"）要求 org 归属匹配，而测试用的匿名认证设备从未被后台分配过 org，导致目录同步一直返回空。照搬 v2.32 的修法，按 `is_anonymous` claim 加了一条新策略（不是无条件放开，真人 CMP 登录仍然只走 org 归属那条），同步记录进本文件对应表定义附近。
*   **插入 7 条测试商品**（`vertical_type='RETAIL'`, `org_id` 留空），验证过用只读诊断 SQL（`SET LOCAL ROLE authenticated` + 模拟 `request.jwt.claims`）确认策略生效后能查到全部 7 条。
*   **全链路真机验证结果（模拟器，真实网络调用，非 mock 数据）**：目录同步成功（"Sync complete: 7 products from Supabase cached"）→ 加入购物车（Espresso x2, $7.00）→ CHECKOUT 按钮渐变正确显示启用态 → TipSelectionDialog（共享组件，自动套用新主题金色，未改动）→ 新做的支付确认面板（账单明细 $7.00 + 税 $0.00 + 小费 18%=$1.26 + 应付 $8.26，数字全部正确）→ 点击 Charge Card 后真实调用 `IdTechPaymentProvider.startSale(826, ...)`，因模拟器没接真实读卡器而真实失败（"Failed to start card acceptance (EMV+CTLS+MSR)"，与本 session 更早测试 `app/iris` 时看到的同一条真实硬件层错误一致）→ 红色 PaymentResultDialog 正确弹出。
*   **一个顺带确认的、非 bug 的现象**：交易记录写入日志显示"MOCK: Transaction recorded (skipped remote)"——这是因为 `app/ourea/build.gradle` 的调试构建变体沿用了 `app/iris` 同款的 `IS_MOCK=true` 配置，`TransactionRepository.recordTransactionRemote()` 按设计在此标志位下跳过远程写入，不是这次改动引入的问题。
*   **结论**：Ourea 现在是一个视觉上对齐 GoldSky 品牌、业务逻辑上真实可跑通（硬件调用层面）的桌面 POS 原型，而不只是界面骨架。

### v2.34 (2026-08-27) — Ourea 视觉身份对齐 GoldSky 品牌 logo (Brand-Consistent Visual Identity)

紧接 v2.33，同一天完善。用户提出"基于新一代 AI POS 的理念完善，界面风格和 logo 一致"——两句话分开澄清后确定范围：

*   **"AI POS 理念"这半句**：用户明确"界面看来不要很 AI，但功能上能发现是 AI 赋能过的"，也就是要真实的 AI 能力（不是 AI 风格的视觉皮肤）。但现在代码里没有任何 LLM/AI API 集成，`feature/apex`（品牌上是"AI 助手"）目前只是个 40 行营收计数器，商品目录/交易记录也都是空的、没有真实种子数据可供任何推荐类功能使用。跟用户确认后，**这次范围只做视觉这一块，真正的 AI 能力（语音搜索/智能推荐/等）另外单独讨论范围再做**，不在这次凭空造。
*   **"界面风格和 logo 一致"这半句，本次实际完成的部分**：v2.33 的第一版视觉是从参考截图（"Posly"）直接借来的纯深色+扁平橙色，和 GoldSky 自己的 logo（`core/ui` 下早就有、但此前没人用过的 `goldsky_logo.png`——金色圆弧 + 带电路纹理的天蓝"翼" + 带星尘纹理的暖橙"眼"）没有关系。这次把 `OureaTheme.kt` 的配色改成直接取自 logo 本身（金色 `#F7C948`、天蓝 `#3AB6E8`、暖橙 `#E0621C`），侧边栏顶部的占位图标换成真实 logo 图片，主 CTA（CHECKOUT / Charge Card）改用金→橙渐变而不是纯色块，选中态导航图标从纯色块改成柔和底色+金色图标（更克制、更"高级感"，避免参考截图那种扁平色块的既视感）。
*   **验证**：`assembleDebug`/`testDebugUnitTest` 保持绿色；模拟器里临时跳过 PIN 门禁（验证完已改回）截图确认：logo 正确显示、选中态图标为柔和金色高亮、CHECKOUT 按钮在有效/禁用两种状态下颜色正确切换。
*   **待办（未做，等用户给范围）**：`feature/apex` 品牌定位（"AI 助手"）和实际内容（营收计数器）的落差此前在功能对齐盘点里就标记过，这次仍未处理；真正的 AI 功能要等有具体范围（语音/推荐/等）和必要的基础设施（LLM API key 等，如果需要）才能动手，不能靠现在这点空数据编出效果。

### v2.33 (2026-08-27) — Ourea（桌面 POS）首个可运行版本 (Ourea First Build)

`app/ourea` 不再是空白——按 v2.30/v2.32 确认的定位（Desktop POS，装 `feature:retail` 的柜台结账逻辑）新建了这个模块，UI 视觉风格参照 `C:\goldsky\Requirment\Ourea` 下的 4 张参考截图（来自另一个叫 "Posly" 的产品的小红书截图，**是视觉参考，不是文字需求文档，也不是要逐像素复刻的规范**）。

*   **范围确认（用户选择）**：只重做结账相关的 UI 视觉风格，复用 `feature:retail` 已验证过的业务逻辑（`RetailViewModel`/`RetailRepository`/`TipSelectionDialog`/`triggerPaymentFlow` 真实支付调用），不新增业务逻辑——参考图里的丰富仪表板分析、应用内菜单分类管理这两块明确排除在这次范围外。
*   **新增内容**：`OureaTheme.kt`（深色导航栏配色，自己的主题，不影响 core/ui 共享主题或其他 app shell 的视觉）、`OureaScreens.kt`（左侧图标导航栏 + 商品网格 + 购物车面板 + 支付确认面板）、`MainActivity.kt`（硬件/支付/认证注册逻辑与 `app/iris` 完全一致，直接照搬而非重新推导）。
*   **诚实的取舍**：参考图里的现金/扫码/会员卡/组合支付四种支付方式，代码里目前只有刷卡（真实 `PaymentProviderFactory` 调用）是有实现支撑的，所以只做了这一个,没有为了视觉还原做三个不会真正工作的假按钮。同理，侧边栏只接了 Cart/Insights(现有)/Transactions(现有)/Settings(现有) 四个有真实页面撑着的图标，参考图里的折扣/消息/通知图标因为代码里没有对应功能，没有做成摆设。
*   **验证**：`:app:ourea:assembleDebug` 通过，模拟器真机安装运行，PIN 解锁后侧边栏+购物车+商品网格正常渲染（当前设备目录为空，显示"No products yet"是真实状态，不是 bug）。全仓库 `assembleDebug`+`testDebugUnitTest` 保持绿色。
*   **未验证**：还没有真实商品数据跑过一次完整的加入购物车→小费→支付确认→真实刷卡这一整条链路（模拟器目前没有同步到目录数据）；`app/iris` 自己的内容原样保留未删除（Iris 的真实定位仍待定，见 v2.30）。

### v2.32 (2026-08-27) — JWT 签名密钥轮换已执行，根因确认修复；发现并修复一个被旧 bug 掩盖的独立 RLS 缺口 (JWT Rotation Executed & Verified — Root Cause Actually Fixed)

紧接 v2.31，同一天内用户在 Supabase 控制台完成了轮换（Legacy HS256 → 新的非对称 ECC P-256，两阶段过渡：旧密钥仍对未过期 token 保留验签能力，需要之后手动 revoke）。这次做了真机验证，结论明确：

*   **验证方法**：在模拟器里跑 `app/iris`，用真实的匿名登录 session（`signInAnonymously`，`role: authenticated`，`is_anonymous: true`）发起设备自注册请求，观察真实的成功/失败结果；中途还在 `public.debug_auth_context()`（临时 SQL 函数，验证完已删除）配合 `DeviceRepository.debugAuthContext()`（临时诊断调用，验证完已删除）确认了 PostgREST 实际赋予这次请求的 Postgres 角色。
*   **确认根因已修复**：轮换后，`current_role`/`jwt_role_claim` 均正确显示为 `authenticated`（此前的核心 bug——每个 authenticated session 被 PostgREST 当 anon 处理——不再发生）。这在架构上说得通：新的非对称密钥体系下 GoTrue 和 PostgREST 从同一个密钥管理源头验签，不再存在 v2.31 里说的"raw string vs base64-decoded"编码歧义。
*   **轮换刚做完时曾报告"仍然失败"，后来查明是另一个独立缺口，不是轮换没生效**：`devices` 表的自注册请求是 `upsert`（`on_conflict=sn`），upsert 需要 SELECT 权限做冲突检测——这个模式此前在 `heartbeats` 表上就出现过一次（`return=representation` 需要重新 SELECT 插入的行）。`authenticated` 角色在 `devices` 上唯一的 SELECT 策略（"Org members can view org devices"）要求 `is_sys_admin()` 或已有 org 归属，一个刚自注册、还没分配 org 的匿名设备两个条件都不满足，upsert 因此被拒。**这个缺口一直存在，只是被"authenticated 被当 anon 处理"这个旧 bug 意外掩盖了**——旧 bug 下请求实际走的是 `anon` 角色，而 `anon` 早就有无条件的 SELECT 策略（v2.29 之前加的），所以自注册"能用"完全是巧合。轮换把认证修对之后，这个一直存在的洞就露出来了。
*   **修复**：没有照抄 anon 那条无条件 SELECT（本文件里另有一段注释记录过，之前给 `authenticated` 开过一次无条件 SELECT，导致任何 CMP 商户管理员都能看到别的租户设备清单，后来专门收窄改掉——不能重蹈覆辙）。改用按 `is_anonymous` claim 区分：只放行"匿名登录的设备 session"，真人 CMP 登录（`is_anonymous: false`）仍然只能走 org 归属那条策略。
    ```sql
    DROP POLICY IF EXISTS "Anonymous devices can view own row for upsert" ON public.devices;
    CREATE POLICY "Anonymous devices can view own row for upsert" ON public.devices
    FOR SELECT TO authenticated
    USING (COALESCE((auth.jwt() ->> 'is_anonymous')::boolean, false));
    ```
    应用方式同 v2.29/v2.31：已通过 Supabase SQL Editor 在生产库执行，同步追加进本文件对应表定义附近。
*   **验证结果**：修复后，同样的自注册请求成功（`Device SN_UNKNOWN registered successfully`，非 mock 分支的真实网络路径）。
*   **未验证 / 后续待办**：
    *   `transactions` 走的是纯 `insert()`（无 `on_conflict`），不会触发同样的 upsert-需要-SELECT 缺口，理论上现在应该能正常写入了，但**没有跑完整的收银流程实测**（只测到设备自注册这一步）——下次有空跑一次真实结账验证 `transactions` 真的落库。
    *   `heartbeats`/`device_shadows`/`device_commands`/`qr_payment_sessions`/`vip_cards`/`coupons` 同理，理论上现在 authenticated 角色应该能正常工作了（根因已修），但没有逐个实测，不排除其中某些也有类似 devices 这种被掩盖的独立缺口。
    *   `devices`/`products` 上 v2.29 加的 anon 策略**仍未收回**——虽然根因已修，但还在旧密钥的 token 过期窗口内，暂缓收回，等确认所有客户端都已经用上新密钥签发的 token 之后再动（同 v2.31 的 TODO）。

### v2.31 (2026-08-27) — JWT 根因修复路径复核：轮换风险被高估，anon RLS 补丁范围有缺口 (JWT Root-Fix Path Re-Assessed)

延续 v2.27 (2026-08-08)/v2.24/v2.23 那条 RLS 修复线，以及本文档未单独成条但已发生的"GoTrue/PostgREST 密钥编码不一致导致 authenticated session 被当 anon 处理"根因诊断（当时决定不轮换、改用 anon 策略打补丁）。这次功能对齐盘点发现两个新情况，合并记录：

*   **anon 策略补丁范围有缺口**：此前只给 `devices`（约1102-1113行）和 `products`（约1134-1137行）补了 `anon` 角色策略；`transactions`（约1202-1230行）、`heartbeats`、`device_shadows`、`device_commands`、`qr_payment_sessions`、`vip_cards`、`coupons` 等仍然只有 `authenticated` 策略，理论上仍会被同一根因问题挡住写入。`transactions` 的 ownership 校验（`device_sn IN (SELECT ... WHERE auth_user_id = auth.uid())`）依赖真实身份，不能像 devices/products 那样简单补一条无条件 `anon` 策略——那会让持有（公开的）anon key 的任何人读写任意设备的交易记录，这对财务表是不可接受的降级，所以这次没有照搬同一个补丁模式。
*   **轮换风险重新核实，比之前评估的低**：把 Supabase 轮换弹窗点名的 11 个 Edge Function（`gs-epos` 6 个、`gs-ssp-cmp` 的 `esp32-ads`、`gs-ssp` 自己的 `create-qr-session`/`submit-acquirer-onboarding`/`sync-acquirer-settlements`/`upload-acquirer-document`）逐个查了源码，**没有一个手动引用 JWT secret 的值**——全部只是走平台自带的 `verify_jwt`（默认开启）网关，函数代码本身不掺和密钥编码。之前"轮换太危险"的判断是在没读这些函数代码、只看轮换弹窗名单的情况下做出的，偏保守。真正的轮换风险只是"轮换那一刻起，旧密钥签发的 token 全部失效，客户端要重新登录/刷新拿新 token"——如果 Supabase 的轮换支持 Standby key 两阶段流程（先激活新密钥、旧密钥仍可验签一段时间、之后再手动 revoke），这个过渡是平滑的，需要在控制台里确认具体是不是这种两阶段模式。

*   **结论 / 待办**：
    *   推荐路径改为轮换到新的非对称 JWT Signing Keys，从根上消除 GoTrue/PostgREST 的编码不一致问题——而不是继续给每张表挨个补 anon 策略（每补一张都是在稀释真实的行级安全，且没有一次性解决问题，后续任何新表都可能踩同一个坑）。
    *   **TODO（轮换成功验证后再做，现在不要动）**：`devices`/`products` 上现在开着的 `anon` 角色策略（1102-1113行、1134-1137行）应该收回/收紧回 `authenticated`-only，因为它们的存在理由（"当前 auth 是坏的"）在轮换后就不成立了。收回前要先确认轮换后 `authenticated` 角色的读写确实恢复正常，不能顺手删。
    *   轮换本身（Supabase 控制台操作）是否真的走两阶段过渡，需要用户在控制台确认后再决定是否执行——这一步没有做，只是把复核结果和待办记录下来。

### v2.30 (2026-08-27) — Aegis 系列重命名执行完成 + Iris/Ourea 归属澄清 (Rename Executed, Iris/Ourea Scope Corrected)

紧接 v2.29 的设计结论，同一天内完成了实际执行，并且中途发现 v2.29 自己对 Iris/Ourea 的归属判断有误，一并记录修正——**这条目是当前权威状态，v2.29 的"现状→目标映射"表格里 Iris/Ourea 那两行已被本条目取代**。

*   **已执行**：`app/aegis`（洗车）→ `app/aegis-wash`；`app/ourea`（原装自助售货）→ `app/aegis-vend`；`app/sentinel`（充电桩）→ `app/aegis-ev`。三者包名/applicationId/模块目录/展示名均按 v2.29 确认的子包规范改好，业务内容不变。`settings.gradle` 同步更新。全仓库 `assembleDebug` + `testDebugUnitTest` 验证通过。`app/aegis-parking` 仍未搭建（`feature/parking` 还是 1 文件占位骨架）。
*   **执行中的一次误判，已被产品侧纠正**：v2.29 曾判断"`app/iris` 现装的完整柜台结账流程（`feature:retail`）应该迁到 Ourea（桌面 POS）名下"，据此把该内容原样复制建了一个新的 `app/ourea` 模块。**产品侧随即纠正：`feature:retail` 那套代码本来就应该属于 Iris，不是 Ourea 的内容**——`app/ourea` 副本已撤销删除，`settings.gradle` 里对应的 `include` 也已移除。
*   **当前准确状态**：`app/iris`（`com.goldsky.ssp.iris`）= `feature:retail` 完整柜台结账流程，确认归属正确。`app/ourea`（桌面 POS）**尚不存在**，其真实功能范围待产品侧另行定义，**不能靠复制 Iris 内容来搭建**——这是本次唯一还悬着的开放问题。

### v2.29 (2026-08-27) — GoldSky 品牌产品线分类澄清 + Aegis 系列拆分设计 (Brand Taxonomy Correction, Design Only — Not Yet Implemented)

`app/*` 四个 app shell（`iris`/`ourea`/`aegis`/`sentinel`）此前是在**没有拿到真实品牌命名规范**的情况下，靠猜测把现有空壳目录和业务内容配对起来的——`iris` 被塞入了完整的柜台结账流程、`aegis` 塞入洗车、`ourea` 塞入自助售货、`sentinel`（一个规范里根本不存在的名字）塞入充电桩。这次由产品侧给出权威澄清，暴露出四个映射全部或部分错误。**本条目只记录设计结论，代码重命名/迁移尚未开始**，是后续实施的依据。

*   **确权的品牌产品线**：
    | 代号 | 中文/含义 | 定位 |
    |---|---|---|
    | GoldSky Raqia | 天空结构 | GS-SSP 本身（系统底座），不是某个具体 app |
    | GoldSky Cael | 天空空间 | CMP，即 `gs-ssp-cmp`（已在该仓库正确使用这一品牌名） |
    | GoldSky Ourea | 山神 | 桌面 POS（Desktop POS，有人值守柜台收银） |
    | GoldSky Iris | 虹 | 手持 POS（Handheld POS） |
    | GoldSky Aegis | 盾 | 无人值守终端**系列品牌**（不是单一 app，见下） |
    | GoldSky Apex | 顶峰 | AI 助手 |

*   **关键澄清：Aegis 不是一个统一 app**。此前实现假设"无人值守"应该是一个用 Flavor/入口区分业态的单一 app（沿用重构前单体的模式），但产品侧明确：**wash / vending / parking / EV 每个业态各自独立构建成一个 app，只是统一挂在 "Aegis" 这个系列品牌下**——即 "GoldSky Aegis Wash"、"GoldSky Aegis Vend"、"GoldSky Aegis EV"、"GoldSky Aegis Parking" 是四个并列的、独立可安装的 app，不是一个 app 内的四个模式。

*   **确认的命名规范**：子包形式。包名 `com.goldsky.ssp.aegis.<vertical>`（如 `com.goldsky.ssp.aegis.wash`），模块目录 `app/aegis-<vertical>`（如 `app/aegis-wash`），applicationId 与包名一致，展示名形如 "GoldSky Aegis Wash"。

*   **现状 → 目标 映射（尚未执行）**：
    *   `app/aegis`（现装洗车内容）→ 改名为 `app/aegis-wash`，包名/applicationId 改为 `com.goldsky.ssp.aegis.wash`。业务内容本身基本不用动，只是壳子命名要对齐系列规范。
    *   `app/ourea`（现装自助售货内容，品牌名用错）→ 改名为 `app/aegis-vend`，包名 `com.goldsky.ssp.aegis.vend`。
    *   `app/sentinel`（现装充电桩内容，"Sentinel" 不是规范里的名字）→ 改名为 `app/aegis-ev`，包名 `com.goldsky.ssp.aegis.ev`。
    *   `app/aegis-parking`：目前 `feature/parking` 仍是 1 文件占位骨架，对应的 app shell 尚未搭建，暂不在这次范围内。
    *   `app/iris`（现装完整柜台结账流程：购物车/小费/收银/收据打印/Insights/Expenses 等）→ 这套内容按定位更接近**桌面 POS**，应迁移/改名为正确的 "Ourea"（Desktop POS），而不是留在 "Iris" 名下。
    *   "Iris"（手持 POS）自己应该承载什么功能，目前还没有明确规格——现有柜台结账流程整体迁给 Ourea 之后，Iris 需要重新定义范围，这是待确认的开放问题，不能凭空杜撰。

*   **为什么会出这个偏差**：品牌命名规范此前既不在本文档、`CLAUDE.md`，也不在任何可检索到的仓库文档里存在记录——这不是"忘记"了已知信息，而是这份信息从未被录入过任何一份可被读取的文档。本条目连同 `CLAUDE.md` 的模块布局章节的同步更新，是把这份此前只存在于产品侧口头澄清里的规范正式固化下来，避免未来任何一次改动再靠猜测复现同样的错误。

### v2.28 (2026-08-09) — MVP 功能实测：远程设备控制完全不可用 (Found via Live Browser Testing)
按 CMP.GOLDSKY.CA 规划建议书的 MVP 验收标准（登录权限、设备绑定、对账大盘、远程触发继电器）逐项在浏览器里实测，而不是只看代码。前三项通过；**第四项——后台远程触发继电器功能，是 MVP 的核心卖点——完全不可用**。
*   **现象**：Device Diagnostics 页面点击 One-Click Remote Restart / Start Service 均返回 "Command failed to send"，网络面板显示 `POST device_commands` 返回 400。
*   **根因**：线上 `device_commands` 表缺少 `payload JSONB` 列，但 `deviceService.sendDeviceCommand()` 每次插入都会带 `payload` 字段——PostgREST 因未知列拒绝请求。本文档的表定义（下方 `CREATE TABLE public.device_commands`）本来就包含这一列，同样是"文档/代码已经是对的，线上从未同步"这一类问题，与 v2.27 的 RLS 缺口同源。
*   **修复**：`ALTER TABLE public.device_commands ADD COLUMN IF NOT EXISTS payload JSONB DEFAULT '{}';`，已在生产库执行并重新在浏览器里验证 REBOOT 与 START_SERVICE 均写入正确的 `payload`。
*   **顺带发现（未修复，需要产品决策）**：Transaction Monitor 的一键补偿（Compensate）功能，遇到设备尚未分配商户（`devices.org_id IS NULL`）的交易时会直接报错"Couldn't resolve this transaction's merchant"且无法处理——线上至少 14 条真实交易记录处于这个状态。这类交易通常正是"ACK Missing"最需要补偿的场景，但目前卡死。

### v2.27 (2026-08-08) — RLS 策略核对与补齐 (Verified Against Live DB)
此前 v2.23–v2.25 记录的多轮"终极修复"从未真正在生产数据库执行成功——直接用 `supabase db query --linked` 核对 `pg_policies` 后发现，`organizations` 表实际只剩一条 `SELECT` 策略，`INSERT`/`UPDATE`/`DELETE` 完全没有策略（RLS 已开启 + 无匹配策略 = 默认拒绝），`locations` 表甚至一条策略都没有。这才是 42501 反复出现、以及门店管理功能完全不可用的真正原因。
*   **organizations**: 按 `is_sys_admin()` 惯例补齐 `INSERT`/`UPDATE`/`DELETE` 三条策略（详见下方 SQL），与已存在的 `SELECT` 策略保持同一套约定，不再使用未落地的 `master_admin_policy`。
*   **locations**: 补齐 v2.22 中记录但从未实际执行的 `SELECT` 与管理员 `ALL` 策略。
*   **已在生产库核实**: 修复后重新查询 `pg_policies` 确认四条策略均已生效；`npm run build`/`tsc --noEmit` 通过。
*   **遗留问题**: 本地 `gs-ssp-cmp/supabase/migrations` 与远程库存在系统性漂移（`supabase migration list --linked` 显示所有本地文件时间戳都对不上远程记录），说明近期的 schema 变更都是通过 SQL 控制台手工执行、从未走迁移文件——这也是本次修复丢失的根本原因，值得后续专项处理。

### v2.27 (2026-08-20) — 工业级闭环：Q3mini UPT、PAX UPTAPI 与云端对账代理 (The Industrial Pivot)
全面确立了以无人值守终端 (UPT) 为核心的架构基准，实现了全厂商工控适配与金融级对账闭环。
*   **硬件分发**: 确立 Q3mini UPT 为无人值守主力机型，PAX IM30 为高性能平替。
*   **工控标准化**: 实装了 GPIO (Digit IO) 触发、MDB 事件驱动 (ExtBoard) 和串口双段读取的最佳实践。
*   **支付 2.0**: 切换至 PAYwizard 本地 Socket 集成 (P3 协议)，建立“诚实报错”机制，杜绝虚假成功。
*   **云端运维**: 实装 V3 Signature 签名代理与 Varsheet API，支持远程注入 Nuvei 参数。
*   **数据韧性**: 引入基于 JSON 文件的防掉电持久化存储与 WorkManager 异步补单队列。

### v2.26 (2026-08-17) — WizarPOS 平台集成方案补齐 (WizarPOS Integration)

### v2.25 (2026-08-16) — 全产品线分类与业务定义 (Full Taxonomy & Specs)
正式确立了五大核心产品线及其业务与硬件交互模型。
*   **多业态定义**: 新增第 11 章，详细规范了 Wash, Vending, Parking, EV, Retail 的业务特征。
*   **硬件分发矩阵**: 定义了不同业态下的通讯协议（MDB vs Modbus vs Serial）与资金流模型（预付 vs 预授权）。
*   **零售分支实装**: 引入了 `retail` 变体，支持有人值守场景下的员工审计与购物车逻辑。

### v2.24 (2026-08-08) — RLS 策略终极穿透 (Final RLS Pass)
解决了由于函数递归与 Returning 子句导致的 42501 权限错误。
*   **透传式策略**: 弃用 `is_sys_admin()` 函数判权，将校验逻辑直接内联至 RLS `WITH CHECK` 中，确保 100% 执行成功。
*   **可见性对齐**: 强化了管理员的 `SELECT` 权限，支持 `insert().select()` 的原子操作反馈。

### v2.23 (2026-08-08) — RLS 权限深度修复 (Security Policy Fix)
解决了商户管理模块在生产环境下的写操作冲突。
*   **函数加固**: 将 `is_sys_admin()` 升级为 `SECURITY DEFINER` 并显式授权，解决了 RLS 递归校验导致的拒绝错误。
*   **策略优化**: 优化了 `organizations` 表的 `INSERT` 策略，确保管理员权限判定具有物理隔离的确定性。
*   **反馈清理**: 移除了前端调试用的 Alert，统一使用 `sonner` 消息系统提供高质量交互。

### v2.24 (2026-08-14) — Vending 业态 Compose UI 实装 (Vending Compose UI)
针对 IM25 小屏终端，实装了基于现代 Compose 框架的 Vending 专用 UI。
*   **状态机架构**: 引入 MVI (Model-View-Intent) 模式，由 `VendingViewModel` 驱动 UI 状态流转。
*   **UI 适配**: 针对 2.8 寸竖屏优化了高对比度布局，包含欢迎页、支付引导页、出货等待页。
*   **动画引导**: 引入了 NFC 支付热区（Hotzone）提示动画，提升无人值守下的支付成功率。
*   **编译链路**: 升级了 Kotlin 2.0 与 Compose Compiler Plugin，支持多产品线编译变体。

### v2.23 (2026-08-14) — 平台全业态架构重构 (Full Product Line Refactoring)
正式建立了 GS-SSP 的多业态分支架构，支持不同机型（IM25/IM30）与不同业务场景。
*   **包名统一**: 全量从 `com.goldsky.carwash` 迁移至 `com.goldsky.ssp`。
*   **编译变体 (Flavors)**: 引入 Gradle Product Flavors，定义了 `wash` (洗车), `vending` (售货), `parking` (停车), `ev` (充电) 四条产品线。
*   **机型自适应**: 引入 `DeviceAdapter` 自动识别 IM25 (紧凑型) 与 IM30 (大屏型)，支持 UI 分流加载。
*   **Manifest 动态化**: 应用名称与 Application ID 根据 Flavor 动态生成，支持同一台开发机安装多个版本。

### v2.22 (2026-08-08) — 商户管理详情与资产划拨 (Asset Management)
深化了 CMP 平台的组织管理能力，支持多门店维度及未归属设备的灵活划拨。
*   **权限闭环**: 为 `locations` 补齐 RLS 策略；增加 `SYS_ADMIN` 对全量设备的管理权限（用于划拨）。
*   **服务扩展**: `orgService` 新增门店 CRUD；`deviceService` 新增未分配设备查询及一键划拨逻辑。
*   **UI 升级**: `OrganizationManagement` 引入侧边详情抽屉（Sheet），集成门店清单与资产划拨工作流。

### v2.21 (2026-08-08) — 权限补丁与交互加固 (Auth & UI Hotfix)
修复了商户管理模块的写权限漏洞并优化了提交反馈。
*   **权限修复**: 为 `organizations` 表补齐了 `INSERT`, `UPDATE`, `DELETE` 的 RLS 策略，解锁 `SYS_ADMIN` 的管理权限。
*   **交互优化**: 为定价管理模块的推流操作增加了失败状态提示（Toast），提升了异常场景下的确定性。

### v2.20 (2026-08-08) — IoT 远程应急启动 (Remote Activation)
实现了从云端控制台直接触发终端继电器的“救火”逻辑。
*   **指令增强**: `device_commands` 表新增 `payload` (JSONB) 字段，支持携带 HEX 指令代码。
*   **终端执行**: `RemoteCommandManager` 实装 `START_SERVICE` 分流，通过 HAL 层 `sendHexString()` 直接驱动物理继电器。
*   **UI/UX**: CMP 控制台新增“Remote Start”交互区，支持按套餐选择远程启动服务，并伴随 TTS 语音提醒。

### v2.19 (2026-08-08) — 全链路进化 (P0-P2 Evolution)
系统已进化至生产级状态，涵盖了安全加固、分级营销与自动化运维。
*   **物理安全**: 引入 PCI 7 防篡改监控，实装 HAL 层级 `getTamperStatus()`。
*   **分级营销**: 实装 VIP 会员阶梯折扣（白金/黄金卡），增强用户忠诚度。
*   **热更新**: 广告引擎支持“秒级”策略热重载，无需重启 App。
*   **自愈运维**: 新增存储自动治理 Worker (Weekly) 与工业级 CRC16 串口校验。

### v2.18 (2026-08-08) — 营销报表实时看板 (Proof of Play)
构建了全链路营销数据采集体系，支持广告曝光与点击率的实时监控。
*   **曝光采集**: 新增 `ad_playback_logs` 表，精准记录每条广告的播放时长与完成状态（播完或被用户点击中断）。
*   **埋点引擎**: 引入 `AnalyticsManager` 异步上报引擎，实现广告播放动作的云端留痕。
*   **实时看板**: 新增 `vw_marketing_summary` 数据库视图，为商户提供 Impressions、Interactions 及平均驻留时长等核心指标。

### v2.17 (2026-08-07) — 资金结算自动化 (Batch Close)
实装了每日自动批次结算逻辑，确保商户交易资金及时清算。
*   **自动化调度**: 使用 `WorkManager` 注册每日周期性任务 `BatchCloseWorker`，调用 PAX `BatchRequest` 进行结算。
*   **手动清算**: 在 **Technician Dashboard 2.0** 新增 “CLOSE BATCH” 拨测按钮，支持人工干预。
*   **审计闭环**: 结算操作同步记录至 `maintenance_records` 与 `audit_logs`（由 RPC 触发）。

### v2.16 (2026-08-07) — 多租户权限深度加固 (Security Hardening)
引入设备私钥与严密的 RLS 策略，确保商户数据物理级隔离。
*   **身份防伪**: `devices` 表引入 `secret_key`。`sync_device_identity` RPC 现在强制校验密钥，防止 SN 冒用攻击。
*   **素材私有化**: `advertisements` 增加 `org_id`。RLS 策略确保终端只能拉取全局或所属商户的素材。
*   **原子联锁**: 增加 `check_playlist_org_consistency` 触发器，防止云端误指派跨租户广告资源。

### v2.15 (2026-08-07) — 云端广告精准投放 (Targeted Delivery)
引入基于规则的动态广告投放引擎，支持时段、日期及优先级控制。
*   **规则模型**: 在 `playlists` 表引入 `targeting_rules` JSONB，支持 `start_hour`, `end_hour`, `days`, `priority` 等。
*   **本地评估**: 新增 `AdTargetingEvaluator`，在终端本地实时过滤并排序有效广告列表，确保离线一致性。
*   **架构升级**: `AdSyncWorker` 现在同步完整的规则元数据，`AdActivity` 根据当前时间动态切换内容。

### v2.14 (2026-08-06) — 引入多厂商硬件抽象层 (Multi-Vendor HAL)
针对集成 ID TECH 和 PAX 两套 SDK 的需求，对硬件交互逻辑进行了深度解耦。确立了以 `HardwareFactory` 为中心的驱动分发机制。
*   **统一接口**: 定义了 `IHardwareProvider`、`IPaymentProvider`、`IScannerProvider` 标准接口，屏蔽厂商 SDK 差异。
*   **PAX 集成路线**: 确立了基于 `POSLink` (AIDL 模式) 与 `NeptuneLite` 的生产级驱动模型。
*   **ID TECH 集成路线**: 确立了基于 `Universal SDK` (USB/Serial 模式) 的驱动模型。
*   **现状评估**: `hardwareVendor` 目前是硬编码常量。PAX 分支已实作框架，但存在 **AIDL 监听器未回调**、**取消接口空实现**等阻断性 bug。扫码/NFC/亮度调节仍走旧路径，尚未完全收敛至 HAL 之下。详见 `docs/pax_integration_spec.md` v1.1。

### v2.13 (2026-08-01) — 补充参考架构四段式合规性核查
新增 §3.4，用行业通用的"①终端发起支付请求 → ②支付网关清算与鉴权 → ③硬件控制与出货确认 → ④云端对账与设备状态"四段式参考架构，逐段核对 §3.3 列出的现状 API，标注 ✅/🟡/🔴。结论：①③④基本遵循（③④各有一处局部缺口：ID TECH 的 void/refund 未接、每日批结算未做），②（网关清算）是唯一真正的空白——ID TECH 的 `GO_ONLINE` 目前故意拒绝而非转发给网关，卡在收单行（Worldpay/Elavon/PayFacto）尚未选定。

### v2.12 (2026-08-01) — 补充半集成支付架构与核心 API 调用清单
新增 §3.3，把 PAX POSLink / ID TECH NEO2 两条"半集成 (Semi-Integrated)"刷卡路径、Stripe 网关托管扫码支付、VIP 闭环余额、优惠券核销、硬件出闸、记账/离线补报/诊断这几层实际会跑到的 API 调用，逐一列成表格（作用/所属文件/入参/出参）。文档层面此前只有 §2.2 一张偏 PAX-only 的时序图和 §3.1/3.2 的配置/串口协议，没有一份"调用点清单"能覆盖当前已经并存的多套支付路径，容易让人以为只有一条主线。

### v2.11 (2026-07-23) — Stripe 接入并跑通完整闭环
选定网关（Stripe，Checkout Session 模式）后，实现了 `_shared/gateways/stripe.ts`：`createPaymentIntent` 建 Checkout Session（`client_reference_id` 存 `tx_id` 用于 webhook 回调对应）；`verifyWebhook` 用 `constructEventAsync` + `SubtleCryptoProvider`（Deno 边缘运行时没有 Node `crypto` 模块）验签，按事件类型分流成 `invalid`/`ignored`/`event` 三态。

部署到 Supabase 后用 Stripe CLI（`stripe listen` / `stripe trigger`）+ 真实测试模式付款做了完整调试，过程中发现并修复两个真实问题（细节见 `docs/qr_payment_integration.md` §3.4）：`payment-webhook` 的 JWT 校验关闭在重新部署已存在函数时可能不生效（Supabase CLI 已知 bug，靠 Dashboard 手动关闭解决）；密钥设置命令手滑导致 `PAYMENT_GATEWAY` 变量的值被设成了 Stripe 密钥本身，让网关选择一直悄悄退化到 stub——靠临时诊断日志定位。**2026-07-23 用 Stripe 测试模式的测试卡实测跑通了全链路**：建会话 → 真实收银页 → 付款 → webhook → `qr_payment_sessions` 正确标记 `PAID`。

剩余已知问题：`success_url`/`cancel_url` 还是占位域名，付款后客户会看到一个报错页（不影响支付本身，但体验待改进）；重复 webhook 的幂等性、webhook 延迟的定时兜底查询这两项还没有专门测过。调试过程中出现过一次 Stripe **live** 模式密钥被贴入对话的情况，已引导用户在 Stripe Dashboard 上 roll 掉；这提醒了一个操作规范：任何密钥都应该由用户自己在本地终端设置，不经过对话过程。

### v2.10 (2026-07-23) — QR 支付网关无关的骨架
应用户要求（"先做成和具体网关无关的"）搭好了 `create-qr-session`/`payment-webhook` 两个 Supabase Edge Function 的骨架（`supabase/functions/`），核心是一个 `PaymentGateway` 接口（`_shared/gateway.ts`）把"下单"和"验签+解析回调"两件事跟具体网关（Stripe/支付宝/微信）完全解耦——两个 Edge Function 只认这个接口，选哪个网关只影响 `_shared/gateways/<name>.ts` 这一个新文件和一个环境变量，不改函数本体。默认生效的是 `stub` 实现（造假 `code_url`，`verifyWebhook` 恒返回 null），保证在没有商户账号之前也能把 `create-qr-session` 全链路跑通（建会话、渲二维码、轮询超时），只是永远等不到 PAID。

客户端配合改动：`QrPaymentRepository.createSession()` 从直接 `INSERT qr_payment_sessions` 改为调用 `create-qr-session`（返回值也从 `Boolean` 改成真实 `code_url`），`MainActivity.initQrPayment()` 渲染这个真实 URL 而不是拼接的假地址。新增 `SupabaseClientProvider.invokeFunction()` 作为 Edge Function 调用的统一入口——supabase-kt 2.6.1 没有 Functions 插件，用了一个专用小 Ktor client，但鉴权 token 仍取自 `client.auth` 这一个共享会话，没有重新引入 v2.7 修的双重匿名身份问题。

`assembleDebug`/`assembleRelease`/`testDebugUnitTest` 全绿；直接 curl 未部署的 Edge Function 端点确认返回干净的 404（`sb-error-code: NOT_FOUND`），验证了 App 侧的失败处理路径行为符合预期。**这些 Edge Function 尚未部署**（`supabase functions deploy` 还没跑过），且真实网关适配器（`_shared/gateways/stripe.ts` 等）尚未实现——这两步仍卡在需要先选定网关+拿到商户凭证。

### v2.9 (2026-07-23) — 结项两个搁置的架构决策
应用户要求（"两个搁置的架构决策，按照评估后的最佳方案"）对 v2.4 提出但一直搁置的两项做出决定并落地，卡支付次要项按要求继续搁置（等厂商 POSLink SDK 文档到位后再处理，本轮不动）。

*   **`vertical_type` 枚举/查找表：决定不建查找表。** 现在系统只有 WASH 一个业态真正在跑（LAUNDRY 只存在于种子数据，从未接入任何 UI），为一个假设的未来业态提前建查找表属于过度设计。改为最小代价修复实际的不一致：`products.vertical_type` 之前是裸 `TEXT`，没有约束，而 `devices.vertical_type` 有 `CHECK (... IN ('WASH','LAUNDRY','EV','VEND'))`——两张表本该同源却一个有约束一个没有，`products` 表能悄悄插入拼错的业态值。现已给 `products.vertical_type` 补上跟 `devices` 完全一致的 CHECK 约束。
*   **`products` 表与 `app_configurations.products` JSONB 的关系：明确为"目录 vs 已发布快照"，不是重复数据。** `ConfigManager` 运行时读的是 `app_configurations.products`（JSONB 快照），从来不查 `products` 表本身——这不是 bug，而是 `app_configurations` 按 `version` 主键做版本化、要求已发布版本不可变（设备靠 `devices.config_version` 钉住某个具体版本）这个设计的必然结果：如果 JSONB 是 `products` 表的实时视图，编辑目录会反向改动已经发布给设备的历史版本，版本化就失去意义了。现状是：`products` 表是可编辑的"目录/草稿"，`app_configurations.products` 是发布时的"冻结快照"，两者故意分离。已在 schema 注释里把这个关系写清楚。**未完全解决的部分**：目前没有任何后台/发布工具，两边种子数据仍是手工对应的，存在人工同步漏改的风险；等以后真的做管理后台时，应该做一个"从 `products` 表组装 `app_configurations.products` 并发布新版本"的 RPC，把手工同步这一步去掉——这属于新增功能而不是架构决策本身，本轮未实现。

### v2.8 (2026-07-23) — 架构收敛：统一数据访问层，纠正 VIP 失败分类
应用户要求（"下一步的优化点，如何把想做的更像一个整体，逻辑合理，架构合理"）做的两轮收敛式重构，不新增功能，只消除已确认会导致 bug 的架构不一致：

**第一轮：统一数据访问层。** `DeviceRepository`/`ConfigManager`/`DiagnosticManager`/`HeartbeatWorker` 之前各自持有独立的裸 Ktor client，`TransactionRepository`/`VipRepository`/`QrPaymentRepository`/`ShadowManager`/`RemoteCommandManager` 则用 `SupabaseClientProvider.client.postgrest`——这种"一部分仓库一套访问方式，另一部分另一套"正是 v2.7 双重匿名身份 bug 的根本模式（两条独立路径、两套心智模型）。现已把前四个也收敛到 `SupabaseClientProvider.client.postgrest`/`.rpc()`，全应用只剩 `AdSyncWorker` 用独立 client（下载公开广告文件，不涉及鉴权/RLS，性质不同，予以保留）。验证：真实 session token 直接对 `products` SELECT、`maintenance_records` INSERT 发请求，均成功，与迁移后代码的请求形状一致。

**第二轮：纠正 VipRepository 的失败分类，而非机械套用离线队列。** 原计划是把 `TransactionRepository` 的离线队列（失败进本地文件、后台 Worker 重放）套用到 `VipRepository`/`QrPaymentRepository`，深入代码后发现这个类比不成立，予以修正：
*   `TransactionRepository` 的队列合理，是因为它写的是**事后审计记录**——洗车已经发生，只是记录动作可以延后补交，重放是安全的（`ecr_ref_num` 唯一约束天然幂等）。
*   `VipRepository.deductBalance()`/`QrPaymentRepository.createSession()` 是**服务前置的同步网关操作**，顾客正站在机器前等结果。更关键的是 `deduct_vip_balance()` RPC 没有幂等键——如果网络失败是发生在"请求已到服务器、只是响应丢了"这种情况，盲目用队列重放会导致**重复扣款**。
*   因此真正要修的不是"加队列"，而是**区分"网络/RPC 调用失败"和"业务上真的拒绝了"**——原来两者都返回 `false`，UI 一律显示"余额不足"，网络故障时这是一句误导用户的错误提示。`deductBalance()` 返回类型改为 `VipDeductResult`（`Success`/`Rejected(reason)`/`NetworkError`），MainActivity 按类型分别提示："余额不足"/"卡已停用"/"卡未识别"/"网络错误请重新拍卡"，且 `NetworkError` 明确不重试，避免重复扣款风险。
*   `QrPaymentRepository.createSession()` 补上了 `retryWithBackoff`（跟 `DeviceRepository.registerDevice()` 一致的即时重试，而非延后队列）——瞬时网络抖动值得在同一次交互里多试几次，而不是让顾客自己手动重新点。
*   顺带把 `VipRepository.getVipCard()`（此前一直未被调用的死代码）也迁到了 postgrest，保持文件内部一致。

模拟器实测：VIP 扣款成功路径（`Success` 分支）无回归，`assembleDebug`/`assembleRelease`/`testDebugUnitTest` 全绿。

### v2.7 (2026-07-23) — 线上联调：修复双重匿名身份与 VIP 交易唯一键冲突
针对 v2.4/v2.5/v2.6 的改动首次在真实（已应用新 schema 的）Supabase 项目上做端到端联调，过程中排查出的问题大部分是线上环境状态问题（详见下方"联调过程"），但也定位并修复了两个真实代码 bug：
*   **发现并修复（严重）：`DeviceRepository` 和 `SupabaseClientProvider` 各自独立匿名登录，产生两个不同的匿名用户**。`DeviceRepository.authenticateDevice()` 之前是自己直接 `POST /auth/v1/signup`，与 `SupabaseClientProvider.ensureAuthenticated()`（supabase-kt SDK 的会话）完全独立。`sync_device_identity()` 用 `DeviceRepository` 的身份调用，把 `device_auth_map` 填的是这个身份；但 `TransactionRepository`/`VipRepository`/`ShadowManager`/`QrPaymentRepository`/`RemoteCommandManager` 全部走 `SupabaseClientProvider.client`，用的是另一个身份——`device_auth_map` 从来没记录过后者，导致所有靠 `device_auth_map` 判权的 RLS 策略对这些仓库永远拒绝，哪怕 `sync_device_identity` 明明返回了 `success:true`。现已改为 `DeviceRepository` 完全复用 `SupabaseClientProvider` 的会话（`SupabaseClientProvider.client.auth.currentAccessTokenOrNull()`），全应用只有一个匿名身份。顺带简化：`DeviceRepository` 不再自己维护 50 分钟 token 有效期缓存，`getAuthToken()` 每次都从 supabase-kt 的会话取最新值（该 SDK 自带后台自动刷新），避免长期运行的收银机进程用到过期 token。
*   **发现并修复：VIP 交易的 `ecr_ref_num` 固定为 `"VIP_$uid"`，同一张卡第二次消费就会撞 `transactions.ecr_ref_num` 的 UNIQUE 约束**，永久失败并卡进离线队列（线上实测复现："duplicate key value violates unique constraint transactions_ecr_ref_num_key"）。已改为 `"VIP_${uid}_${System.currentTimeMillis()}"`，每次尝试唯一。
*   **联调过程中定位到的环境问题（非代码 bug，记录备查）**：项目里有一个遗留的 `on_auth_user_created` 触发器挂在 `auth.users` 上，导致匿名注册报 500，已由用户手动 `DROP TRIGGER` 清除；另外多次出现"schema 文件明明重新跑了，但 seed data /函数体/RLS 状态却还是旧的"，根源是 SQL Editor 的编辑框里残留了之前粘贴的内容，点"运行"时把整个缓冲区都执行了一遍——不是脚本本身的问题，用空白编辑框重新粘贴整份文件后问题消失。
*   模拟器上完整验证：匿名登录 → 设备注册 → `sync_device_identity` → 刷卡支付（PENDING→PAID→ACK_RECEIVED）→ VIP 扣款（`deduct_vip_balance` RPC，余额从 2500 分正确扣至 2100 分）全链路打通，且可重复执行不再冲突；`assembleDebug`/`assembleRelease`/`testDebugUnitTest` 全绿；测试过程中在本地积累的 14 条陈旧离线队列记录（每次模拟器重启都会生成新的随机 mock SN，导致旧记录的 device_sn 再也匹配不上 `device_auth_map`）已清理，真实设备不会有这个问题（硬件 SN 不会变）。

### v2.6 (2026-07-22) — Schema 改为整表重置，种子数据补全
应用户要求（"schema 中的新建表加入 drop 语句，因为数据库中已经有了一版；seed data 需要再完整一些"）调整了 `docs/supabase_full_schema.sql` 的应用策略与种子数据覆盖面：
*   **整表重置**：文件开头新增 0.1 节，在所有 `CREATE TABLE` 之前对本文件管理的每一张表执行 `DROP TABLE IF EXISTS ... CASCADE`（以及 `DROP VIEW IF EXISTS public.vw_active_fleet`）。这是一个刻意的策略转向：本项目尚未有真实设备/客户数据（未出货、无真实流量），整表重置比"追踪哪些约束变更（NOT NULL、FK ON DELETE、CHECK 取值）无法通过 `ALTER` 幂等应用"要简单可靠得多。文件头部新增醒目警告：**这份文件现在是破坏性的**，一旦仓库开始承载真实生产数据，必须先改回纯增量迁移写法才能再次执行。原先 `devices.org_id` 的"安全网" `ALTER TABLE ... ADD COLUMN IF NOT EXISTS` 也一并移除（不再需要，因为表总是从空重建）。
*   **种子数据补全**：`transactions` 补齐 `PENDING`/`DECLINED`/`VOIDED`/`REFUNDED` 四种此前完全没有示例数据的状态（对应 v2.5 新加的刷卡可靠性状态机）；新增 `heartbeats`（3 条）、`app_error_logs`（1 条）、`maintenance_records`（1 条）、`device_commands`（1 条）——这四张表此前种子数据完全为空，无法在不接真实设备的情况下验证索引、`vw_active_fleet` 视图或 `RemoteCommandManager` 的订阅路径；`app_configurations` 新增 org 2（LAUNDRY）的配置行，使 `ConfigManager` 的 `org_id` 租户过滤（v2.4）有真实的多租户数据可选，而不是只能走单租户代码路径；`qr_payment_sessions` 补充 `PAID`/`EXPIRED` 示例，覆盖状态机的终态分支。
*   本轮同样尚未在真实 Supabase 项目上应用——执行前请再次确认这是你愿意接受的整表重置，而不是要保留的现有数据。

### v2.5 (2026-07-22) — 刷卡支付可靠性加固
应用户要求（"下一步的开发重点" → 选择先做卡支付可靠性）实现了 `docs/card_payment_integration.md` §3.1 的三项高优先级资金安全待办，详见该文档的更新记录（同一批改动，避免重复描述）。核心变化：
*   `transactions` 表的 `payment_status` CHECK 约束新增 `PENDING`；刷卡在调用 `ProcessTrans()` 前先落一条 `PENDING` 行，批准后原地更新为 `PAID`（不再插入第二行），杜绝"银行已扣款、本地无痕迹"的崩溃窗口。
*   顺带修复一个相邻 bug：硬件 ACK 失败时，原代码用同一个 `ecr_ref_num` 再插入一条 `VOIDED` 记录，会撞 `ecr_ref_num` 的 UNIQUE 约束——现已改为更新同一行。
*   新增 `MainActivity.paymentInFlight` 标志与配套的 `TransactionRepository.updatePaymentStatus()` / `PaymentService.ResultCallback` / `PaymentService.voidOrRefund()`；刷卡或 VIP 扣款进行中时，取消按钮与 60 秒支付超时的自动关闭均被抑制（提示"处理中请稍候"），避免 UI 提前解除但银行侧交易仍在后台继续执行的静默不一致。
*   新增 `PaymentService.refundTransaction()` 与 `voidOrRefund()` 自动降级（VOID 失败自动改走 REFUND），两者都失败时触发 `DiagnosticManager` CRITICAL 告警要求人工介入；REFUND 的 `transType` 编码未经真实 POSLink 文档核实，已在代码与文档中标注。
*   已在模拟器上完整跑通刷卡模拟支付的端到端链路（PENDING 写入被 RLS 拒绝 → 正确落入离线队列 → PAID/ACK_RECEIVED 状态更新 → 收据打印，`Ref#` 与预写的 `ecr_ref_num` 保持一致），验证方式为真实 `adb`/logcat 观察而非纸面检查；`assembleDebug`/`assembleRelease`/`testDebugUnitTest` 全绿。
*   本轮同样尚未在真实 Supabase 项目上应用 schema 变更（`payment_status` CHECK 约束新增 `PENDING`），需要人工执行更新后的 `docs/supabase_full_schema.sql`。

### v2.4 (2026-07-22) — 表结构运维/扩展性核查与修复
应用户要求（"分析目前的表结构是否合理，来有效支撑系统运维和发展"→"直接解决以上发现的问题"）对 `docs/supabase_full_schema.sql` 做了一轮更彻底的核查，重点是 RLS 策略覆盖度与多租户隔离，而不只是字段名对齐。**这份 SQL 尚未在真实 Supabase 项目上执行**，以下改动全部只存在于本地文件中，需要人工在 Supabase SQL Editor 或 `supabase db push` 里应用。

*   **发现并修复（严重）：`devices`/`locations`/`transactions`/`device_shadows` 四张表此前都是"RLS 已开启，但一条策略都没有"**——PostgREST 对没有匹配策略的表默认拒绝所有非 service-role 请求，意味着这四张表对 `anon`/`authenticated` 角色 100% 读写失败（不是"降级"，是彻底不可用）。其中 `transactions` 影响最大：`TransactionRepository` 的每一次交易审计写入都会静默失败并永久落入离线补报队列，从未真正到达云端。已为四张表补齐 `device_auth_map` 范围化的策略；`devices` 单独用一条宽松的自注册策略（`FOR ALL USING(true)`），因为设备第一次注册时 `device_auth_map` 里还没有它的记录，无法用该表做范围限定。
*   **发现并修复：双重 Supabase 客户端未共享登录态**。`DeviceRepository` 内部用原始 Ktor client 真正执行了匿名登录；但 `SupabaseClientProvider.client`（`TransactionRepository`/`ShadowManager`/`QrPaymentRepository`/`VipRepository`/`RemoteCommandManager` 都用它）虽然装了 `Auth` 插件，却从未调用登录，所有请求实际上都以 `anon` 身份发出。新增 `SupabaseClientProvider.ensureAuthenticated()`，在 `MainActivity.extractDeviceIdentity()` 的异步链路最前面调用。
*   **发现并修复：`DiagnosticManager` 一直用裸 `anon` key 发请求**，从未使用真实设备 token，导致 `app_error_logs`/`maintenance_records` 的写入无论其他修复是否到位都会被 RLS 拒绝。已改为优先用 `DeviceRepository.getAuthToken()`。
*   **用 `sync_device_identity(p_sn)` RPC 替换 `checkDeviceActive()`**：`SECURITY DEFINER` 函数在返回 `is_active`/`org_id` 的同时，顺带把 `(auth.uid(), device_sn, org_id)` upsert 进 `device_auth_map`——**这正好解决了 v2.3 里"发现但未修复"的那一项**（谁来写 `device_auth_map`）。答案是：设备用匿名 session 首次联网并调用这个 RPC 时自动写入，不需要额外的供应链/后台预录入流程。
*   **发现并修复：`ConfigManager.tryFetchRemoteConfig()` 此前完全没有租户过滤**，直接取全表按时间倒序的第一行——多租户环境下，任何设备收到的都是"全平台最后一次插入的那个 org 的配置"，与自己所属租户无关。已改为 `loadConfig(context, orgId)`，`orgId` 为 null（设备身份尚未解析出来）时直接跳到 cache/assets 层，不冒险拉取无关租户的配置。
*   **发现并修复：`vip_cards.balance` 用 `NUMERIC(10,2)` 浮点货币**，与仓库里其余表（`transactions`/`qr_payment_sessions` 等）统一的"以分为单位存整数"惯例不一致，`deduct_vip_balance()` RPC 内部还要 `/100.0` 转换，累积浮点误差风险。已改为 `balance_cents INTEGER`，RPC 直接整数运算，Kotlin 侧 `VipCard.balance_cents`/`DeductBalanceResult.new_balance_cents` 同步改名改类型。
*   **发现并修复：`app_error_logs`/`maintenance_records` 的设备外键是 `ON DELETE CASCADE`**——删除一台设备会把它的历史故障/维保记录一起删掉，审计/服务履历应该在设备下线后依然可查。已改为 `ON DELETE SET NULL`（`heartbeats` 保持 `CASCADE`，纯遥测数据没有留存价值）。
*   **新增缺失索引**：`app_error_logs`/`maintenance_records`/`heartbeats`/`transactions`/`playlists` 均按 `device_sn`（+部分按 `created_at`/`status`）补充索引——原表在这些高频查询列上完全没有索引，设备数/流水量增长后这些表的运维查询会全表扫描。
*   **收紧 `qr_payment_sessions` 的 RLS 策略**：原策略是 `TO anon, authenticated USING(true)`，对所有人开放；但 `tx_id` 是客户端生成的毫秒时间戳，可枚举，等于任何人都能刮取任意设备的扫码会话数据。已收紧为仅 `authenticated`，并用 `device_auth_map` 范围化。
*   **发现并修复（脚本级 bug）：种子数据里 `device_auth_map` 的 INSERT 使用了虚构的 `auth_user_id` UUID**，这些 UUID 在真实的 `auth.users` 表里并不存在，会直接违反外键约束，导致整个 schema 脚本执行到这一步就中断——这是本地没有 Postgres 可实际跑一遍脚本、靠人工通读发现的。已删除该 INSERT，改为注释说明 `sync_device_identity()` 会在设备首次联网时自动填充这张表。
*   **有意搁置（产品/架构决策，非 bug）**：(1) `products.vertical_type` 目前是自由文本而非 CHECK 枚举或独立查找表；(2) `products` 既是一张表又允许 `app_configurations.products` 里塞 JSONB 副本，两者关系未定义——这两项需要你先确认产品方向（是否要支持"未预注册的临时商品"、配置快照是否需要独立于 `products` 表版本化）才能决定怎么改，不属于我能单方面判定的技术修复。
*   **模拟器实测验证**（非仅编译通过）：`assembleDebug`/`assembleRelease`/`testDebugUnitTest` 全绿；在 `PAX_IM30_MOCK` 模拟器上安装运行，`onCreate`/`extractDeviceIdentity()` 的整条新链路（`ensureAuthenticated()` → `registerDevice()` → `syncDeviceIdentity()` → `applyActiveState()` → `loadInitialConfig()`）实际跑通，无崩溃：因线上 Supabase 项目**尚未应用**这份新 schema，`sync_device_identity` RPC 返回 404、匿名登录因项目未开启 Anonymous Sign-In 而失败——均按设计优雅降级（配置回退到 assets 层，UI 正常渲染），符合"离线优先，绝不因云端不可用而阻塞/崩溃"的既定原则。**额外发现一项需要人工处理的运维事项**：线上 Supabase 项目的 Auth 设置里 Anonymous Sign-In 当前是关闭状态，这是项目配置问题，不是代码 bug——应用这份新 schema 之前，需要先在 Supabase Dashboard 的 Authentication → Providers 里开启 Anonymous Sign-In，否则 `DeviceRepository`/`SupabaseClientProvider` 的整条鉴权链路会持续失败。

### v2.3 (2026-07-22) — 数据库 Schema 统一与代码/表结构一致性核查
应用户要求，核查了每一个 Kotlin 数据类与其对应 Supabase 表/RPC 的字段是否严格匹配（`kotlinx.serialization` 按字段名精确匹配，不匹配会静默丢数据或直接请求失败），并把所有建表脚本统一到 `docs/supabase_full_schema.sql` 一个文件里。
*   **`vip_cards` / `qr_payment_sessions` 表、`deduct_vip_balance()` RPC 此前只存在于 `supabase/migrations/*.sql`，`docs/supabase_full_schema.sql`（"Full Database Schema"）里完全没有**——现已合并进去，`supabase/migrations/` 目录已删除，避免两份 schema 各自漂移。
*   **发现并修复：`app_configurations` 表结构与 `AppConfig.kt` 解码形状不匹配**。原表是单个 `payload JSONB` 列，但 `ConfigManager.tryFetchRemoteConfig()` 把 REST 行直接解码成 `AppConfig`（顶层要 `products`/`settings`/`branding`）。这意味着即使云端配置行存在且请求成功，`products`/`settings`/`branding` 也会静默退化为空/默认值，日志还显示"Loaded config from CLOUD"，云端配置这条链路实际从未真正生效过。已改为顶层 JSONB 列并补充种子数据。
*   **发现并修复：`HeartbeatWorker` 的请求体字段名 `sn` 与 `heartbeats` 表的列名 `device_sn` 不一致**，导致每次心跳上报都会被 PostgREST 以"列不存在"拒绝——这与模拟器实测时观察到的 `HeartbeatWorker` 持续 `RETRY` 完全吻合。已把 Kotlin 端字段改名为 `device_sn`（而不是改表，因为其余所有表都统一用 `device_sn` 这个命名）。
*   **顺带修复：`HeartbeatWorker.getSn()` 此前硬编码返回占位符 `"IM30_HARDWARE_SN"`**（代码里甚至留了注释承认这是待办）。新增 `DeviceRepository.persistDeviceSn()`，在 `MainActivity.extractDeviceIdentity()` 解析出真实/模拟 SN 后持久化到 SharedPreferences，供没有 DAL 访问权限的后台 Worker 读取真实值。
*   `docs/supabase_full_schema.sql` 新增/补全的种子数据：一条真正匹配新 schema 形状的 `app_configurations` 示例行、三张 `vip_cards`（含一张余额不足、一张已停用，UID `VIP_CARD_UID_6789` 与模拟器 mock NFC 检测的硬编码值一致，可端到端测试 `deduct_vip_balance()`）、一条 `qr_payment_sessions` 示例行。
*   已跑 `assembleDebug` / `assembleRelease` / `testDebugUnitTest` 全绿确认无回归；数据库侧的两处修复（heartbeats 字段名、app_configurations 结构）尚未在真实 Supabase 项目上重新应用/验证，需要人工执行新的 `docs/supabase_full_schema.sql`。
*   **发现但未修复（需要你的决策，不是纯技术 bug）：`device_auth_map` 表从未被任何代码写入过**。`heartbeats`/`app_error_logs` 的 INSERT 策略、`products` 的 SELECT 策略都要求 `device_sn IN (SELECT device_sn FROM device_auth_map WHERE auth_user_id = auth.uid())`，但没有任何地方在设备匿名登录后把 `(auth_user_id, device_sn, org_id)` 写进这张表——种子数据的注释里其实也承认了这点（"To test RLS, you must manually insert a record"）。实际后果：**只要设备走匿名鉴权流程，`heartbeats`/`app_error_logs` 的写入会被 RLS 永久拒绝**（这可能是心跳持续 `RETRY` 的另一重原因，字段名不匹配只是其中之一）。没有实现的原因是这需要先回答一个产品/供应链问题——"新设备第一次联网时，它的 `org_id` 应该由谁、以什么方式决定？"（管理员后台预先按 SN 录入？设备自注册到一个默认租户？）——这不是我能替你决定的业务逻辑，需要你明确供应链模型后再实现自动写入 `device_auth_map` 的逻辑。

### v2.2 (2026-07-22) — 支付流程可配置化
*   `KioskSettings` 新增 `print_receipt_enabled`（是否打印小票，云端可配置，默认 `false`）与 `payment_method_mode`（0=全部/1=仅卡支付/2=仅扫码，默认 0）。
*   新增 `ReceiptPrinterManager`，封装 `com.pax.dal.IPrinter`（新增的本地占位桩），硬件不可用时自动降级为日志 mock 打印，不阻塞支付流程。
*   `payment_method_mode` 非 0 时，支付方式选择弹窗（"Select Payment Method"）整页跳过，直接进入对应的单一支付流程；为 0 或非法值时行为不变（展示两个选项，安全兜底）。
*   顺带修复：`PaxScannerManager` 的硬件可用性检测此前只用 `Class.forName` 判断类是否可加载，但本仓库自己的 `com.pax.**` 占位桩类本身就一直在 classpath 上，导致该检测在任何环境（含模拟器）下都会误判"真实硬件可用"，进而在无真实硬件时走真实分支并空指针崩溃，用户会卡在"Tap Card"界面。已修正为额外探测 `getDal(context)` 是否真返回非空对象；新写的 `ReceiptPrinterManager` 从一开始就采用了修正后的写法。
*   均已在模拟器上实测跑通三种模式 (0/1/2) 的完整交互，非纸面检查。
*   详见 `docs/card_payment_integration.md`。

### v2.1 (2026-07-22) — 安全与可靠性加固
本轮针对文档中标注为"必须实现"但代码尚未覆盖的缺口做了实现，详见各章节内嵌的 **[v2.1]** 标记。核心变化：
*   VIP 余额扣减改为服务端 RPC 原子操作，堵住客户端直接改表的漏洞。
*   扫码支付从客户端伪造轮询改为真实的云端会话表轮询（网关 webhook 对接仍待完成，见第 10 章）。
*   串口指令新增 ACK 读取与重试，不再是"发了就当作成功"。
*   新增离线交易补报队列，网络中断期间的交易不再丢失审计记录。
*   新增密钥健康监控、设备合法性网关（`devices.is_active`）与远程 LOCK/UNLOCK 的实际执行逻辑。
*   Release 包开启代码混淆与资源瘦身。
*   新增首批单元测试（ACK 帧解析、离线队列、密钥健康状态机）。
*   详见第 10 章「已实现清单」与「待实现功能 / Roadmap」。

---

## 1. 角色定义与职责 (Actor Responsibilities)

### 1.1 IM30 终端 (Android App)
作为系统的控制核心，IM30 负责用户交互、支付处理及硬件调度。
*   **Vertical Engine**: 根据云端下发的 `vertical_type` 动态渲染 UI（如洗车 2x2 布局或洗衣列表）。
*   **ConfigManager**: 实现“三级降级”配置加载逻辑，支持多租户产品目录。
*   **DiagnosticManager**: 实时监听异常并记录技术员维护轨迹，实现故障追溯。
*   **Identity Provider**: 提取 PAX 硬件 SN，作为唯一合法标识。
*   **WashStateMachine**: 管理支付流转，并根据 `Product.attributes` 执行对应的硬件指令。
*   **HAL Layer**: 统一封装 Serial, MDB 与 Pulse 指令。

### 1.2 GS-SSP 云端 (Supabase Backend)
作为系统的运管平台，负责设备群的集中控管。
*   **Provisioning API**: 根据终端 SN 下发对应商户的费率、指令映射及功能开关。
*   **Transaction Audit**: 记录完整交易流水，对比银行支付结果与硬件执行结果。
*   **Realtime Bridge**: 通过 WebSocket 推送紧急指令（如重启、远程停止、调价通知）。
*   **Telemetry Analytics**: 分析各站点设备的在线率及硬件故障趋势。

### 1.3 硬件控制平台 (Relay/MDB Controller)
作为洗车机的物理执行机构。
*   **Instruction Executor**: 接收并解析来自 IM30 的 HEX 指令。
*   **Local Timer**: (针对 Pulse/Simple Serial 模式) 接收指令后独立开启继电器并倒计时，保证即使 App 崩溃，洗车流程也能按时结束。
*   **Feedback Loop**: 发送 ACK 信号给 IM30，确认洗车动作已启动。

---

## 2. 端到端流程设计 (End-to-End Flows)

### 2.1 启动与合法化流程 (Provisioning)
展示设备开机如何获取参数并建立“合法运行”状态。

```mermaid
sequenceDiagram
    participant App as IM30 App
    participant Cache as Local Storage
    participant Cloud as Supabase / MAXSTORE
    
    App->>App: 提取 PAX Serial Number (SN)
    App->>Cache: loadConfig() -> 载入上次成功运行的参数
    Note over App: 界面立即可用 (Offline First)
    
    App->>Cloud: GET /config?sn={SN}
    alt SN 合法且有版本更新
        Cloud-->>App: 返回最新 JSON (价格, 指令映射, 维护 PIN)
        App->>Cache: 更新本地 config_cache.json
        App->>App: 动态刷新 UI (Reload Wash Packages)
    else 连接失败/SN非法
        App->>App: 维持 Cache 运行，红色/黄色健康灯亮起
    end
    
    App->>Cloud: POST /online (汇报上线: SN, AppVersion, NetType)
```

#### 2.1.1 设备身份与门店归属 (Device Identity & Store Binding, v2.51)

上图是早期 IM30 的配置拉取示意。现行做法：终端匿名登录 Supabase，再用 SN + 设备密钥把这次登录绑定到设备；此后所有「这台终端属于哪家店」的判断都由服务端从 `device_auth_map` 取，终端从不自报门店。

```mermaid
sequenceDiagram
    participant T as 终端 (Ourea / Iris / Aegis)
    participant DB as Supabase
    participant C as Cael (系统管理员)

    T->>DB: 匿名登录 (每次重装/会话过期都是新用户)
    T->>DB: registerDevice: upsert 自己那一行 (版本/状态)
    T->>DB: sync_device_identity(SN, 本地密钥)
    alt 设备还没有密钥 (首次)
        DB-->>T: 新密钥 + org_id，终端保存密钥
    else 密钥正确
        DB-->>T: org_id, is_active
    else 密钥缺失/错误
        DB-->>T: invalid_secret (设备上记一次被拒)
        Note over C,DB: Cael 显示「身份被拒」→ 重置身份后下一台连上的终端认领
    end
    C->>DB: cmp_assign_device (有交易则拒绝跨店)
    DB-->>DB: 改 devices + device_auth_map，下发 SYNC_CONFIG，写审计
    loop 每 60 秒 (Ourea / Iris)
        T->>DB: sync_device_identity
        DB-->>T: org_id 变了 → 弹窗「已移到其他门店」→ 重新载入
    end
```

### 2.2 交易闭环与硬件联动 (Transaction & Hardware)
核心设计目标是“收钱”与“硬件动作”的原子化。

**[v2.1]** 发起刷卡前新增 `KeyHealthMonitor` 前置校验；硬件指令改为 `SerialPortManager.sendCommandWithAck`，单次发送在 500ms 内等待 `[0xBB][Status][Checksum][0xEE]` 反馈帧，超时/故障最多重试 3 次后才判定为硬件失败并触发 VOID。云端写入（`POST /transaction`）若因断网失败，会落入 `OfflineQueueManager` 本地队列，由 `TransactionReplayWorker` 联网后补报，不再直接丢失。

```mermaid
sequenceDiagram
    participant User as 用户
    participant App as IM30 App
    participant Gateway as PAX POSLink (Bank)
    participant HW as 控制板 (Relay)
    participant Cloud as Supabase (Log)

    User->>App: 选择 $8 Premium 套餐
    App->>App: 锁定订单 ID (TID + Timestamp)
    App->>App: KeyHealthMonitor.isPaymentAllowed()? [v2.1]
    alt 密钥健康异常
        App->>App: 拒绝发起交易，显示"终端已锁定"
    else 密钥健康正常
        App->>Gateway: 发起 SALE 请求 ($8)
        Gateway-->>App: 授权成功 (Approved, AuthCode)
        App->>App: KeyHealthMonitor.recordResult(...) [v2.1]

        Note over App: 进入 ACTIVATING 状态 (UI 锁定)

        loop 最多 3 次 [v2.1]
            App->>HW: 发送 HEX: AA 01 08 55 (Premium)
            HW-->>App: [0xBB][Status][Checksum][0xEE] 或超时(500ms)
        end
        alt ACK 有效 (Status=已接收/执行中)
            App->>App: 显示 Success, 播报语音
            App->>Cloud: POST /transaction (Status: SUCCESS)
            Cloud--xApp: 若写入失败 -> OfflineQueueManager 排队 [v2.1]
        else 3 次均超时/故障
            App->>App: 触发自动退款逻辑
            App->>Gateway: 发起 VOID 请求 (撤销授权)
            App->>App: 显示“设备故障已退款”
            App->>Cloud: POST /transaction (Status: HARDWARE_FAIL_REFUNDED)
        end
    end
```

---

## 3. 接口协议规格 (Interface Specs)

### 3.1 云端配置模型 (Sample)
```json
{
  "device_id": "PAX_SN_123456",
  "config_version": "2026.07.21.01",
  "packages": [
    { "id": "p1", "label": "Starter", "price": 400, "cmd": "AA010455" },
    { "id": "p2", "label": "Deluxe",  "price": 600, "cmd": "AA010655" }
  ],
  "settings": {
    "maintenance_pin": "1234",
    "telemetry_sec": 900
  }
}
```

### 3.2 串口通讯协议 (Serial Protocol)
*   **波特率**: 9600 bps, 8-N-1
*   **指令结构**: `[Header(0xAA)] | [Mode] | [Value] | [Footer(0x55)]`
*   **常用码表**:
    *   `AA 01 04 55`: 4分钟模式
    *   `AA 01 06 55`: 6分钟模式
    *   `AA 01 08 55`: 8分钟模式
    *   `AA 00 00 55`: 紧急停止 (Emergency Stop)
*   **[v2.1] 反馈帧（已实现，见 8.1）**: `SerialPortManager.sendCommandWithAck()` 发送指令后等待 `[0xBB][Status][Checksum][0xEE]`，500ms 超时、最多重试 3 次。**Checksum 当前实现为 `XOR(Header, Status)`，这是合理占位，尚未与真实继电器板协议文档核对，量产前必须与硬件厂商确认。**

### 3.3 半集成支付架构与核心 API 调用清单 (Semi-Integrated Payment Architecture & Core API Inventory)

**"半集成 (Semi-Integrated)"在本平台里的准确含义**：App 只负责"传金额进去、拿结果出来"，敏感卡片数据（磁道、芯片明文、PIN）、密钥管理、EMV/CTLS 内核处理全部封装在终端/读卡器一侧，App 进程从不接触、也不存储任何明文卡片数据——这是行业标准做法，好处是显著缩小 App 自身的 PCI-DSS 合规范围（能落在 SAQ A-EP，而不是要求全量合规的 SAQ D）。**但不是本平台所有支付路径都是这个模式**，下面按实际架构性质分组，不要混为一谈：

| 路径 | 是否半集成 | 原因 |
| :-- | :-- | :-- |
| PAX POSLink（刷卡，当前主线） | ✅ 半集成 | App 只发 `PaymentRequest`（金额+ECR参考号）给本机 `127.0.0.1:10009` 的 PAX 内部 AIDL 进程，卡片数据在 PAX 自己的安全模块里处理，App 只收到 `resultCode`/`authCode` |
| ID TECH NEO2（刷卡，多厂商 HAL 备选路径） | ✅ 半集成 | App 只调 `emv_startTransaction`/`ctls_startTransaction`/`msr_startMSRSwipe` 传金额，卡片数据在读卡器自己的安全硬件里处理，App 只收到 `IDTEMVData.result` 等状态码 |
| WizarPOS PAYWizard（刷卡，Q3mini UPT 主线，v2.27 新增） | ✅ 半集成，且比 PAX/ID TECH 更彻底 | App 完全不直连读卡器/EMV kernel，只通过本机 Socket (`127.0.0.1:6666`) 把金额/订单号交给独立的 WizarPOS 官方支付 App（PAYWizard/Nuvei），卡片数据、EMV 处理、密钥全部在对方进程里，App 进程连 SDK 级别的卡片对象都接触不到。完整 API/协议清单见第 13 章，不在本节重复列出——该路径独立于本节 3.3.1-3.3.7 的厂商 SDK 直连式 HAL 抽象 |
| Stripe QR（扫码支付） | ❌ 不是半集成，是**网关托管收银页** | 客户在**自己手机**上打开 Stripe 托管的收银页完成支付，App 全程不经手任何支付信息，连"半集成"的直连读卡器都没有，PCI 范围比半集成更小（SAQ A） |
| VIP 余额扣款 | ❌ 不适用 PCI 分类 | 不涉及银行卡，是纯内部储值账本操作，直接调己方 Supabase RPC |

---

#### 3.3.1 半集成刷卡支付层 — PAX POSLink（当前主线）

| API / 方法 | 作用 | 所属文件 | 入参 | 出参 |
| :-- | :-- | :-- | :-- | :-- |
| `PaymentService.startCardPayment()` | 发起 SALE 交易（Tap/Insert/Swipe），先过 `KeyHealthMonitor` 密钥健康前置校验 | `payment/PaymentService.kt` | `amountInCents: Int`, `txRefNum: String`, `callback: PaymentCallback` | 回调 `onSuccess(txId, refNum)` 或 `onFailure(errorMsg)`；内部经 `PosLink().ProcessTrans()`，读 `paymentResponse.resultCode`（`"000000"`=批准） |
| `PaymentService.voidTransaction()` | 撤销一笔未结算的授权（硬件故障时的第一选择） | `payment/PaymentService.kt` | `refNum: String`, `callback: ResultCallback` | 回调 `onSuccess()` 或 `onFailure(errorMsg)` |
| `PaymentService.refundTransaction()` | 冲正一笔已结算的交易（VOID 失败后的降级路径） | `payment/PaymentService.kt` | `refNum: String`, `amountInCents: Int`, `callback: ResultCallback` | 回调 `onSuccess()` 或 `onFailure(errorMsg)`；`transType=5` 是按行业惯例的占位值，**未经真实 POSLink 文档核实** |
| `PaymentService.voidOrRefund()` | 统一容错入口：先试 VOID，失败自动降级 REFUND，两者都失败则要求人工对账 | `payment/PaymentService.kt` | `refNum: String`, `amountInCents: Int`, `onResolved: (success, method) -> Unit` | `onResolved(success: Boolean, method: "VOID"\|"REFUND"\|"NONE")` |
| `KeyHealthMonitor.isPaymentAllowed()` / `recordResult()` | 发起交易前的密钥健康门禁；每次交易结果反馈进状态机（连续 2 次密钥类失败即锁定终端） | `payment/KeyHealthMonitor.kt` | `recordResult(resultCode: String?, message: String?)` | `isPaymentAllowed(): Boolean`, `lockReason(): String?` |

#### 3.3.2 半集成刷卡支付层 — ID TECH NEO2（多厂商 HAL 备选路径，本轮加固对象）

| API / 方法 | 作用 | 所属文件 | 入参 | 出参 |
| :-- | :-- | :-- | :-- | :-- |
| `HardwareFactory.getPaymentProvider()` | 按 `hardwareVendor` 配置返回对应厂商的支付驱动实例（当前只有 IDTECH 分支） | `payment/hardware/HardwareFactory.kt` | `context: Context`, `vendor: String` | `IPaymentProvider` 实例 |
| `IdTechPaymentProvider.startSale()` | 并发武装插卡(EMV)+拍卡(CTLS)+刷卡(MSR) 三通道，谁先出结果谁生效 | `payment/hardware/idtech/IdTechPaymentProvider.kt` | `amountInCents: Int`, `ecrRefNum: String`, `callback: PaymentCallback` | 回调 `onSuccess(authCode, refNum)` 或 `onFailure(errorMsg, isHardwareFault)` |
| `IdTechPaymentProvider.cancelCurrentTransaction()` | 用户中途取消：同时取消三通道 + 熄灭背光，防止 USB 句柄锁死 | `payment/hardware/idtech/IdTechPaymentProvider.kt` | 无 | 无返回值（副作用：三通道停止监听） |
| `IdTechPaymentProvider.voidTransaction()` / `refundTransaction()` | 冲正/退款接口 | `payment/hardware/idtech/IdTechPaymentProvider.kt` | `refNum: String`（refund 另需 `amountInCents: Int`）, `callback: PaymentCallback` | **恒定** `onFailure("... not yet implemented for ID TECH")`——尚未接入真实网关，诚实报未实现而非假装成功 |
| `classifyEmvResult()` | 把 SDK 原始状态码（`IDTEMVData.result`）映射为业务分类 | `payment/hardware/idtech/EmvResultClassifier.kt` | `result: Int` | `EmvResultCategory`（`APPROVED`/`DECLINED`/`ONLINE_AUTH_REQUIRED`/`TIMEOUT`/... 共 10 类，纯函数，已单元测试覆盖） |
| `IdTechHardwareProvider.getFirmwareVersion()` / `getSerialNumber()` | 读取读卡器固件版本/物理序列号，用于运维面板与云端设备身份 | `payment/hardware/idtech/IdTechHardwareProvider.kt` | `context: Context`（仅 `getSerialNumber`） | `String`（失败时分别返回 `"FW_UNKNOWN"`/`"SN_UNKNOWN"`） |

#### 3.3.3 网关托管扫码支付层 — Stripe Checkout（非半集成）

| API / 方法 | 作用 | 所属文件 | 入参 | 出参 |
| :-- | :-- | :-- | :-- | :-- |
| `QrPaymentRepository.createSession()` | 调云端 Edge Function 建支付会话，拿网关签发的真实收银页 URL | `payment/QrPaymentRepository.kt` | `txId: String`, `deviceSn: String`, `amountCents: Int` | `code_url: String?`（渲染成二维码；失败返回 `null`） |
| `PaymentService.generateQrCode()` | 把 `code_url` 本地渲染成二维码位图，纯本地 ZXing 操作 | `payment/PaymentService.kt` | `url: String`, `width/height: Int = 300` | `Bitmap?` |
| `QrPaymentRepository.pollUntilPaid()` | 轮询会话状态直到 `PAID`/`CANCELLED`/`EXPIRED` 或超时 | `payment/QrPaymentRepository.kt` | `txId: String`, `maxAttempts: Int = 60`, `intervalMs: Long = 2000` | `Boolean`（仅当后端真实标记 PAID 才返回 true，从不本地伪造成功） |
| `create-qr-session`（Edge Function，服务端） | 唯一持有网关密钥的地方；调 `PaymentGateway.createPaymentIntent()` 建 Stripe Checkout Session | `supabase/functions/create-qr-session/index.ts` | HTTP Body：`tx_id`, `device_sn`, `amount_cents` | `{ code_url: string }` |
| `payment-webhook`（Edge Function，服务端） | 唯一能把 `qr_payment_sessions.status` 写成 `PAID` 的地方；验签+幂等更新 | `supabase/functions/payment-webhook/index.ts` | Stripe 推送的 webhook 请求体+签名头 | 200/401（对网关的响应），副作用：`UPDATE qr_payment_sessions ... WHERE status='PENDING'` |

#### 3.3.4 闭环储值支付层 — VIP 余额（不涉及银行卡，直连己方 RPC）

| API / 方法 | 作用 | 所属文件 | 入参 | 出参 |
| :-- | :-- | :-- | :-- | :-- |
| `VipRepository.getVipCard()` | 按 NFC 拍卡读到的 `card_uid` 查会员卡 | `payment/VipRepository.kt` | `uid: String` | `VipCard?`（`card_uid`, `balance_cents`, `is_active`） |
| `VipRepository.resolveCardUidByQrCode()` | 按扫码扫到的 6 位会员码（2026-09-20 由 12 位缩短）反查 `card_uid` | `payment/VipRepository.kt` | `qrCode: String` | `String?`（card_uid，查不到返回 null） |
| `VipRepository.deductBalance()` | 调 `deduct_vip_balance` RPC 原子扣款（校验+扣减在同一 Postgres 事务里，行锁防并发重复扣款） | `payment/VipRepository.kt` | `uid: String`, `amountInCents: Int` | `VipDeductResult`：`Success(newBalanceCents)` \| `Rejected(reason)` \| `NetworkError` |

#### 3.3.5 优惠券 / 会员码核销层（非支付类 RPC，用于折扣计算）

| API / 方法 | 作用 | 所属文件 | 入参 | 出参 |
| :-- | :-- | :-- | :-- | :-- |
| `CouponRepository.redeemCoupon()` | 调 `redeem_coupon` RPC 原子核销（存在性/有效期/次数/租户校验+计数在同一事务里） | `payment/CouponRepository.kt` | `code: String`, `deviceSn: String` | `CouponRedeemResult`：`Success(type, value, applicableProductId)` \| `Rejected(reason)` \| `NetworkError` |

#### 3.3.6 硬件出闸执行层（授权通过后，触发继电器/出水）

| API / 方法 | 作用 | 所属文件 | 入参 | 出参 |
| :-- | :-- | :-- | :-- | :-- |
| `DispenseEngine.dispense()` | 支付成功后的唯一入口，按云端配置选协议适配器(`PulseCreditAdapter`等)+确认策略(`FramedAckStrategy`等) | `dispense/DispenseEngine.kt` | `job: DispenseJob`（`amountCents`, `startHex`, `deviceSn`, `txRef`）, `isSimulationMode: Boolean`, `onProgress: (unitsSent, totalUnits) -> Unit` | `DispenseOutcome`：`Confirmed` \| `DeliveredUnconfirmed` \| `Failed(reason)` |
| `SerialPortManager.sendCommandWithAck()` | 发送单帧 hex 指令并等待继电器板 ACK 帧，超时/故障最多重试 3 次 | `serial/SerialPortManager.kt` | `hexStr: String`, `timeoutMs: Int = 500`, `maxRetries: Int = 3` | `Boolean`（是否收到有效 ACK） |
| `SerialPortManager.sendHexString()` / `sendBytes()` | 无确认的裸发送（用于不回 ACK 的旧款板子） | `serial/SerialPortManager.kt` | `hexStr: String` 或 `data: ByteArray` | `Boolean`（是否成功写出串口，不代表板子执行了） |

#### 3.3.7 记账、离线补报与诊断层（跨所有支付路径复用）

| API / 方法 | 作用 | 所属文件 | 入参 | 出参 |
| :-- | :-- | :-- | :-- | :-- |
| `TransactionRepository.recordTransaction()` | 写入一笔新交易记录（银行授权前预写 PENDING，防止崩溃导致有钱无痕迹） | `payment/TransactionRepository.kt` | `context: Context`, `record: TransactionRecord`（`device_sn`, `amount`, `payment_status`, `ecr_ref_num`, `payment_method`, `product_id` 等） | `Boolean`；失败自动降级进 `OfflineQueueManager` 本地队列 |
| `TransactionRepository.updatePaymentStatus()` / `updateHardwareStatus()` | 翻转已有行的支付状态（PENDING→PAID/VOIDED/REFUNDED）或硬件执行状态 | `payment/TransactionRepository.kt` | `context: Context`, `ecrRefNum: String`, `status: String` | `Boolean`；同样失败降级进离线队列 |
| `OfflineQueueManager.enqueue()` / `drain()` | 文件落盘的断网重试队列；联网后由 `TransactionReplayWorker` 定期调 `drain()` 补报 | `payment/OfflineQueueManager.kt` | `enqueue`: `filesDir: File`, `op: PendingOp`；`drain`: `filesDir: File`, `send: suspend (PendingOp) -> Boolean` | `enqueue` 无返回值；`drain` 无返回值，副作用是把失败的 op 重新写回队列文件 |
| `DiagnosticManager.reportError()` | 上报关键故障供云端运维可见（如 `IDTECH_HARDWARE_FAULT`/`HARDWARE_PULSE_FAIL`/`VOID_AND_REFUND_FAILED`） | `payment/DiagnosticManager.kt` | `sn: String`, `code: String`, `severity: String = "ERROR"`, `trace: String? = null` | `Job`（可选 `.join()` 等待，供崩溃处理器这类"进程即将退出"场景使用） |

### 3.4 参考架构四段式合规性核查 (Reference Architecture Compliance Check)

行业通用的无人值守收单终端参考架构把支付/出货全链路拆成四段：**① 终端发起支付请求 → ② 支付网关清算与鉴权 → ③ 硬件控制与出货确认 → ④ 云端对账与设备状态**。逐段核对 GS-SSP 当前实现（对应 §3.3 的具体 API），标注遵循程度：

| 状态 | 含义 |
| :-- | :-- |
| ✅ | 已实现，符合参考架构要求 |
| 🟡 | 部分实现，存在已知的局部缺口 |
| 🔴 | 未实现/明确留白 |

#### ① 💳 终端发起支付请求 API — ✅ 基本遵循

| 参考要求 | GS-SSP 现状 |
| :-- | :-- |
| 调用方：边缘客户端/大屏 UI → 支付终端接口 | `MainActivity` → `PaymentService`（PAX）/ `IdTechPaymentProvider`（ID TECH），见 §3.3.1/3.3.2 |
| 协议：本地 SDK / TCP / Serial / HTTP | PAX 走本机 AIDL（`127.0.0.1:10009`）；ID TECH 走本地 USB SDK 直连——均属"本地 SDK"一类 |
| 传输：交易金额、交易类型、超时时间 | PAX：`PaymentRequest.amount`+`transType`+`CommSetting.timeout="60000"`；ID TECH：`emv_startTransaction(amount, ..., 30, ...)`/`ctls_startTransaction(amount, ..., 30, ...)`，30 秒超时显式传参 |
| 作用：唤醒终端硬件，引导刷卡/插卡/Tap | `IdTechPaymentProvider.startSale()` 并发武装插卡(EMV)+拍卡(CTLS)+刷卡(MSR) 三通道，同时唤醒三种输入方式（见 §3.3.2 表） |

#### ② 🔐 支付网关清算与鉴权 API — 🔴 当前唯一真正未打通的环节

| 参考要求 | GS-SSP 现状 |
| :-- | :-- |
| 调用方：终端 → 收单行网关（Worldpay/Elavon/PayFacto） | 🟡 PAX：封装在 `PosLink().ProcessTrans()` 内部，是黑盒——PAX 自己的证书化模块处理 ISO 8583 报文，App 侧代码看不到也不需要实现 |
| 加密卡密文、KSN、TID、交易金额 | 🔴 ID TECH：`GO_ONLINE`/`GO_ONLINE_CTLS` 回调（`emvTransactionData()`）正是该把加密数据转发给网关的节点，**目前故意实现为拒绝而非转发**——`reader?.emv_completeTransaction(false, ...)`，见 §3.3.2。此前版本这里是伪造批准，本轮已改为"拒绝而非造假"消除资金安全风险，但这不等于环节②被实现，只是把"假成功"换成了"诚实失败" |
| 收单行解密 → 卡组织扣款 → 返回 Approval/Decline | 🔴 尚无任何真实网关对接代码。Worldpay/Elavon/PayFacto 三选一未定；SDK jar 内置的 `WorldPay`/`forwardTransaction` 类可用但未接线，另两家无对应实现 |
| KSN/TID 传递 | 🔴 `device_getKSN()`、Terminal ID 获取均在 API 清单内但从未被调用 |

**结论**：这是四段里唯一"设计上明确留白"的环节，卡在收单行选择——选定后才能确定该往哪个具体网关接、用哪套协议（Worldpay 走 SDK 内置桥接类；PayFacto/Elavon 目前证据显示更可能走 PAX 原生认证路径而非 ID TECH，见此前分析）。

#### ③ ⚙️ 硬件控制与出货确认 API — ✅ 机制遵循，🟡 ID TECH 失败闭环不完整

| 参考要求 | GS-SSP 现状 |
| :-- | :-- |
| 调用方：边缘控制服务 → 设备控制器/继电器板 | `DispenseEngine.dispense()` → `SerialPortManager`，见 §3.3.6 |
| 协议：MDB / GPIO / RS232 / MQTT | 用 RS232（`SerialPortManager` 走 UART_1，对应 `/dev/ttyS1`）；本场景（洗车继电器）不需要 MDB/MQTT，不算缺口 |
| 出货指令、状态查询、ACK/NACK | `SerialPortManager.sendCommandWithAck()` 解析 `[0xBB][Status][Checksum][0xEE]` 帧，映射 `OK/FAULT/TIMEOUT/MALFORMED`，500ms 超时、重试 3 次 |
| 出货失败 → 触发撤单/退款 API | 🟡 PAX 路径完整：`startFinalizationSequence` 硬件失败分支调 `PaymentService.voidOrRefund()`。**ID TECH 路径这一环是断的**：`IdTechPaymentProvider.voidTransaction()`/`refundTransaction()` 恒定返回"未实现"（见 §3.3.2），插卡成功但出闸失败时钱退不回去 |

#### ④ ☁️ 云端对账与设备状态 API — ✅ 基本遵循，一处已知缺口

| 参考要求 | GS-SSP 现状 |
| :-- | :-- |
| 协议：HTTPS REST / WebSocket | Supabase Postgrest/RPC/Edge Function（HTTPS）+ Supabase Realtime（`RemoteCommandManager`，WebSocket） |
| 交易凭证（Token/AuthCode） | `TransactionRepository.recordTransaction()` 写 `auth_code`/`ecr_ref_num`，见 §3.3.7 |
| 设备心跳 | `HeartbeatWorker`（周期性 WorkManager 任务） |
| 故障日志 | `DiagnosticManager.reportError()`，本轮已把 ID TECH 硬件故障接入（`IDTECH_HARDWARE_FAULT`） |
| 每日 Batch 结算状态 | 🔴 未实现，`docs/card_payment_integration.md` §3.2 已记录为已知缺口："需确认由网关自动完成还是需要 App/后端显式触发" |

#### 总体结论

四段里 **①③④ 基本遵循参考架构**（③④ 各有一处局部缺口：ID TECH 的 void/refund 未接、每日批结算未做），**唯独②（网关清算）是真正的空白**——不是实现质量问题，是尚无网关可接。这也是为什么本轮的优先级判断始终是：先确定收单行、拿到密钥注入信息，环节②才有具体的下手点；在此之前继续深化 ID TECH，价值仅限于①③④这三段的通用加固（本轮已完成的 CTLS 接线、USB 静默授权、状态码分类、并发解析防重复等，均属于此类）。

---

## 4. 无人值守稳定性设计 (Resilience)
1.  **Watchdog（双层）**:
    *   硬件层：`IDeviceControl.watchdogFeed()` 每 15s 喂狗，App 整体死锁/挂起时由 PAX 硬件强制重启整机。
    *   软件层：注册全局 `UncaughtExceptionHandler`（`MainActivity.setupCrashHandler`），Java/Kotlin 异常崩溃时先上报 `DiagnosticManager`（最多等待 2s 让上报发出，避免被 `System.exit` 打断），再拉回 `MainActivity`。**[v2.1]** 崩溃上报此前是发后不等（fire-and-forget），已修正为有界等待。
2.  **Network Resilience**: `DeviceRepository` 的直连 HTTP 调用（认证、设备注册）已接入指数退避重试 (`retryWithBackoff`，3 次/初始 500ms/上限 8s)。**[v2.1]** 此前全仓库未实现，现为部分覆盖——基于 WorkManager 的 Worker（心跳、广告同步、交易补报）依赖 `Result.retry()` 自带的退避策略，未额外包装。
3.  **Kiosk Mode**: 锁定状态栏、导航栏，屏蔽 HOME 键，确保用户无法退出支付界面。
4.  **[v2.1] 离线交易补报 (Offline Transaction Replay)**: `TransactionRepository` 的云端写入失败时落入 `OfflineQueueManager`（本地 JSON 文件队列），由 `TransactionReplayWorker` 每 15 分钟 + 联网条件触发重放，成功后出队、失败继续保留顺序等待下一轮。
5.  **[v2.1] 密钥健康监控 (Key Health Gate)**: `KeyHealthMonitor` 连续 2 次疑似密钥/PIN Pad 相关的 POSLink 失败即锁死刷卡通道，技术员在维护面板执行"强制同步"时一并清除该锁定。
6.  **[v2.1] 设备合法性网关与远程锁定 (Device Access Gate)**: `DeviceAccessManager` 统一管理两类锁定来源——`devices.is_active`（管理员后台禁用）与 `RemoteCommandManager` 收到的 `LOCK`/`UNLOCK` 实时指令，锁定状态持久化于 SharedPreferences，支付入口 (`showPaymentDialog`) 统一拦截，健康灯新增黑色表示"已锁定"。

---

## 5. 行业基准：竞争对手架构模式 (Industry Benchmarks)

为确保 GS-SSP 具备行业领先的专业性，系统架构对标竞争对手（如 Nayax, Cantaloupe）普遍采用的 7 大核心模块。

### 5.1 设备身份与注册 (Device Provisioning)
*   **机制**: 设备出厂烧录唯一 ID (SN/IMEI)，首次上线必须向云平台注册。
*   **云端返回**: 合法性确认、商户绑定信息 (MID/TID)、初始配置版本号。
*   **👉 行业共识**: 设备必须先“被平台认可”，才能开始工作。

### 5.2 配置拉取 (Configuration Fetch)
*   **机制**: 采用“设备主动拉取 + 平台被动推送”双机制。
*   **内容**: 费率映射 (Min ↔ $)、支付开关、网络参数、UI 素材、运营参数。
*   **👉 行业共识**: 所有配置必须可远程下发，且必须具备版本号管理。

### 5.3 密钥注入与安全 (Key Injection / Security)
*   **机制**: 满足 PCI/EMV 要求。支持远程密钥更新 (DUKPT)。
*   **逻辑**: 设备实时监控密钥状态。若密钥异常，立即禁止交易并上报。
*   **👉 行业共识**: 密钥健康状态是设备能否收款的“生死线”。

### 5.4 计费模型 (Tariff / Pricing Model)
*   **机制**: 云端统一管理映射规则，终端仅负责执行。
*   **支持**: 固定费率、阶梯费率、封顶价、峰谷调价。
*   **👉 行业共识**: 计费规则逻辑严禁写死在终端代码中。

### 5.5 实时控制 (Remote Command & Push)
*   **机制**: 基于 MQTT/WebSocket 长连接实现秒级响应。
*   **功能**: 远程重启、锁定设备、即时调价、远程诊断。
*   **👉 行业共识**: 必须具备双向实时通道，否则无法实现运营级管理。

### 5.6 状态汇报 (Telemetry / Heartbeat)
*   **机制**: 30~60s 高频心跳。
*   **画像**: 硬件健康 (CPU/温控)、网络信号 (RSSI)、支付成功率、运营状态 (硬件占用/空闲)。
*   **👉 行业共识**: 终端必须持续汇报画像，否则平台无法进行精细化运营。

### 5.7 交易流程 (Payment Flow)
*   **流程**: 订单生成 -> 支付请求 -> 银行授权 -> 硬件执行 -> 云端留痕。
*   **审计**: 交易必须在云端产生完整链路日志，用于财务对账与风控。
*   **👉 行业共识**: 交易必须云端留痕，实现全链路审计。

### 🏆 行业共同做法总结与实现要求

| 模块 | 行业标准做法 | GS-SSP 实现要求 | **[v2.1] 实现状态** |
| :--- | :--- | :--- | :--- |
| **设备注册** | 云端验证合法性 | **必须实现** (基于 PAX SN) | ✅ 已实现，并新增 `devices.is_active` 网关拦截支付入口 |
| **配置管理** | 主动拉取 + 云端推送 | **必须实现** (三级降级逻辑) | ✅ 已实现 (`ConfigManager`) |
| **密钥注入** | 安全决定收款权限 | **必须实现** (POSLink 托管) | 🟡 部分实现：`KeyHealthMonitor` 基于结果码关键字匹配锁定收款，**具体 PAX 错误码尚未对照真实 POSLink 文档核实**；DUKPT 远程密钥更新本身仍托管于 POSLink SDK，未在 App 侧实现 |
| **计费模型** | 云端统一管理 | **必须实现** (配置驱动 UI) | ✅ 已实现，`Product.attributes` 驱动 UI 与指令 |
| **实时控制** | MQTT / WebSocket | **强烈建议** (Supabase Realtime) | ✅ 已实现，`RemoteCommandManager` 支持 `REBOOT` / `SYNC_CONFIG` / `LOCK` / `UNLOCK` |
| **状态上报** | 心跳 + 硬件健康 | **必须实现** (TelemetryService) | ✅ 已实现 (`HeartbeatWorker`，15 分钟周期) |
| **交易流程** | 云端留痕 / 审计 | **必须实现** (Transaction Table) | ✅ 已实现，并新增离线补报 (`OfflineQueueManager` + `TransactionReplayWorker`) 防止断网丢单 |

---

## 6. IM30 终端详细设计 (IM30 Detailed Design)

IM30 端的 App 采用 **MVVM (Model-View-ViewModel)** 架构，结合 **Repository** 模式，确保业务逻辑与硬件、网络层解耦。

### 6.1 模块架构 (Module Architecture)
*   **UI Layer (Activity/Layout)**: 仅负责数据展示与用户交互事件捕获。
*   **ViewModel Layer**: 维护当前 `WashState` 状态机，驱动支付流转。
*   **Repository Layer**: 
    *   `ConfigManager`: 封装三级降级逻辑（Remote > Cache > Asset）。
    *   `PaymentService`: 封装 POSLink 调用逻辑，处理 `ProcessTrans` 返回结果；**[v2.1]** 发起交易前经 `KeyHealthMonitor` 前置校验。
    *   `VipRepository`: **[v2.1]** 余额扣减改为调用 Supabase `deduct_vip_balance` RPC（服务端原子校验+扣减），不再由客户端直接 PATCH 表。
    *   `QrPaymentRepository`: **[v2.1] 新增**，创建/轮询 `qr_payment_sessions` 会话，替代此前客户端伪造的轮询结果。
    *   `TransactionRepository`: 交易写入失败时经 `OfflineQueueManager` 落盘排队。
    *   `DeviceRepository`: **[v2.1]** Auth Token 持久化于 SharedPreferences（50 分钟 TTL 刷新），直连请求接入指数退避；新增 `checkDeviceActive()` 查询远程锁定状态。
*   **Access Control Layer**: **[v2.1] 新增**
    *   `DeviceAccessManager`: 统一管理 `devices.is_active` 与远程 `LOCK`/`UNLOCK` 两类锁定来源，支付入口单点拦截。
    *   `KeyHealthMonitor`: 追踪 POSLink 密钥相关失败，达到阈值即锁死刷卡通道。
*   **Offline Resilience Layer**: **[v2.1] 新增**
    *   `OfflineQueueManager`: 文件队列，暂存断网期间失败的交易写入。
    *   `TransactionReplayWorker`: WorkManager 周期任务，联网后重放队列。
    *   `NetworkUtils.retryWithBackoff`: 直连 Ktor 请求的通用指数退避封装。
*   **HAL Layer (Hardware Abstraction)**: 
    *   `SerialHAL` (`SerialPortManager`): 封装 `com.pax.dal.IUart`。**[v2.1]** 新增 `receive()` 读取反馈帧，`sendCommandWithAck()` 提供超时+重试。
    *   `ScannerHAL`: 封装 `com.pax.dal.IScanner`。

### 6.2 三级配置同步策略 (3-Tier Config Strategy)
1.  **Level 1 (Memory)**: 启动后 `ConfigManager` 持有单例，全局共享。
2.  **Level 2 (Internal Storage)**: 每次拉取远程配置成功后，写入 `app_config.json`。
3.  **Level 3 (Assets)**: 内置 `default_config.json`，确保设备即使从未联网也能在默认价格下运行。

### 6.3 稳定性保障 (Resilience)
*   **Kiosk 守护**: 屏蔽安卓系统级弹窗，接管 `onBackPressed`。
*   **崩溃自重启**: 注册全局 `UncaughtExceptionHandler`（`setupCrashHandler`），**[v2.1]** 崩溃时先有界等待（≤2s）`DiagnosticManager` 上报完成再重启，避免 `System.exit` 抢跑丢失崩溃遥测。
*   详见第 4 章「无人值守稳定性设计」，第 4 章为完整版，此处不重复列出离线补报 / 密钥健康 / 设备锁定网关等细节。

---

## 7. GS-SSP 云端后台详细设计 (Cloud Detailed Design)

后端采用 **Supabase (Serverless + PostgreSQL)** 架构，提供实时高可用的数据支持。

### 7.1 核心数据库设计 (Key Database Schema)
*   **`devices` 表**:
    *   `sn`: 主键，物理序列号。
    *   `mid/tid`: 商户与终端编号（用于支付路由）。
    *   `config_version`: 当前设备正在运行的配置版本。
    *   `is_active`: 管理员手动锁定开关。**[v2.1]** 该列已在 `docs/supabase_full_schema.sql` 的 `devices` 表定义中；`DeviceRepository.checkDeviceActive()` 读取并驱动 `DeviceAccessManager`。
*   **`app_configs` 表**:
    *   `version`: 时间戳版本号。
    *   `payload`: JSONB 类型，存储价格、指令映射、维护密码。
*   **`transactions` 表**:
    *   `ecr_ref_num`: PAX 生成的交易参考号。
    *   `amount`: 金额。
    *   `payment_status`: APPROVED / DECLINED / VOIDED.
    *   `hardware_status`: ACK_RECEIVED / TIMEOUT / ERROR.
*   **[v2.1] `vip_cards` 表 — 写权限已收紧**: `anon`/`authenticated` 角色的 `INSERT`/`UPDATE`/`DELETE` 已在 `docs/supabase_full_schema.sql` 中 revoke；余额扣减唯一合法路径是 `deduct_vip_balance(p_card_uid, p_amount_cents)` RPC（`SECURITY DEFINER`，行锁防并发双花）。此前客户端直接 `PATCH` 该表是可被反编译 APK 绕过的安全漏洞，现已修复。
*   **[v2.1] `qr_payment_sessions` 表（新增）**: 定义见 `docs/supabase_full_schema.sql`。
*   **[v2.2]** 该表原本没有任何种子数据用于验证 Cloud 层配置是否真的生效，且列结构（`payload` JSONB 单列）与 `AppConfig.kt` 的解码形状（顶层 `products`/`settings`/`branding`）不匹配——`ConfigManager.tryFetchRemoteConfig()` 直接把 REST 行解码成 `AppConfig`，`payload` 列不会被展开，导致即使云端配置行存在，`products`/`settings`/`branding` 也会静默退化成空值/默认值，日志却仍显示"Loaded config from CLOUD"。已在 `docs/supabase_full_schema.sql` 中改为顶层 JSONB 列（`products`/`settings`/`branding`）并补充了一条种子数据，与代码实际解码形状对齐。
    *   `tx_id`: 主键，交易 ID。
    *   `device_sn` / `amount_cents`: 发起设备与金额。
    *   `status`: `PENDING` / `PAID` / `EXPIRED` / `CANCELLED`。`anon`/`authenticated` 仅有 `INSERT`/`SELECT` 权限，**只有 service role（支付网关 webhook）能写 `PAID`**，防止客户端伪造支付成功。
    *   **⚠️ 待办**: 目前仅有会话表和轮询逻辑，尚未接入真实支付宝/微信/Stripe 的 webhook 来实际写入 `PAID`，见第 10 章。

### 7.2 实时控制链路 (Realtime Pipeline)
*   **Push 通知**: IM30 订阅 Supabase 的 `device_commands` 表变更。
*   **远程动作**: 管理员在 Web 后台插入一条 `REBOOT` 记录，终端通过 WebSocket 实时捕获并执行。
*   **[v2.1]** `LOCK` / `UNLOCK` 指令此前是空实现（只打日志），现已接入 `DeviceAccessManager.setRemoteLock()`，真正阻断终端的支付发起入口。

---

## 8. 硬件平台详细设计 (Hardware Detailed Design)

通过 RS232 串口与洗车机控制板（继电器）进行工业级可靠通讯。

### 8.1 帧结构规范 (Frame Specification)
*   **发送帧 (IM30 -> MCU)**: `[0xAA][Mode][Value][0x55]`
    *   `Mode`: 0x01 (开始), 0x00 (停止)。
    *   `Value`: 时间或档位代码。
*   **反馈帧 (MCU -> IM30)**: `[0xBB][Status][Checksum][0xEE]`
    *   `Status`: 0x00 (已接收), 0x01 (执行中), 0x02 (故障)。

### 8.2 安全逻辑 (Safety Logic)
*   **硬件自锁定**: 控制板应具备“心跳超时自动复位”功能。若 IM30 在运行中死机且未发送 STOP 指令，控制板在到达预设最大时长后应强制切断电源，防止水资源浪费。**⚠️ 待办**: 此为对控制板固件的要求，App 侧无法验证，需与硬件厂商确认已实现。
*   **ACK 确认机制**: 发送指令后 500ms 内未收到 `0xBB` 反馈，App 自动重试 3 次，若全部失败则触发支付 `VOID`。**[v2.1] ✅ 已实现** (`SerialPortManager.sendCommandWithAck`)，Checksum 校验算法为占位实现，需与硬件文档核对（见 3.2）。

---

## 9. 动态广告引擎详细设计 (Dynamic Ad Engine Design)

广告引擎负责终端在空闲状态下的多媒体展示，支持云端异步分发与本地高性能循环播放。

### 9.1 数据模型 (Database Schema)
*   **`advertisements` 表**:
    *   `id`: UUID。
    *   `media_url`: 素材下载地址 (Supabase Storage)。
    *   `media_type`: `VIDEO` / `IMAGE`。
    *   `md5_hash`: 文件指纹，用于完整性校验和版本对比。
*   **`playlists` 表**:
    *   `device_sn`: 关联特定终端。
    *   `ad_id`: 关联广告素材。
    *   `play_order`: 播放顺序索引。

### 9.2 同步与缓存机制 (Sync & Cache)
*   **Background Worker**: 基于 `WorkManager` 实现，每 2 小时检查一次云端 `playlists`。
*   **增量下载策略**: 
    1.  对比云端 `md5_hash` 与本地文件。**[v2.1] ✅ 已实现**：此前 `AdSyncWorker` 只按文件是否存在判断，同 ID 素材内容变更后永远不会重新下载；现已用 `MessageDigest("MD5")` 真正比对本地文件与 `ad.md5_hash`。
    2.  下载缺失或变更的素材至 `context.filesDir/ads/`。
    3.  删除不再属于 `playlists` 的旧素材以释放空间。
*   **MD5 校验**: 确保下载过程无损，防止视频文件损坏导致播放器卡死。**[v2.1] ✅ 已实现**：下载完成后二次校验 MD5，不匹配则删除该文件，避免播放器加载到损坏素材。

### 9.3 播放器实现 (Playback Implementation)
*   **AdActivity**: 核心播放容器。
*   **混合队列**: 统一管理视频流与位图资源。
*   **降级播放**: 若同步任务从未成功或存储为空，系统强制回退至 `res/raw/ad_placeholder`。
*   **统计上报**: 每次素材完整呈现后，记录一次 `play_event` 并异步上报云端，用于生成展示效果报表。

---

## 10. v2.1 已实现清单与待实现功能 (Implemented & Roadmap)

### 10.1 本轮已实现 (Implemented)
| 领域 | 变更 | 涉及文件 |
| :--- | :--- | :--- |
| 构建 | 修复 Supabase-kt 2.x/3.x 依赖版本混用 (`auth-kt`→`gotrue-kt`，`createChannel`→`channel`)，锁定整个 group 版本 | `app/build.gradle`, `SupabaseClientProvider.kt`, `RemoteCommandManager.kt`, `ShadowManager.kt` |
| 安全 | VIP 余额扣减改为服务端 RPC 原子操作，收回客户端直接写表权限 | `VipRepository.kt`, `docs/supabase_full_schema.sql` |
| 支付 | 扫码支付改为真实云端会话轮询，替代客户端伪造成功 | `QrPaymentRepository.kt`, `docs/supabase_full_schema.sql`, `PaymentService.kt`, `MainActivity.kt` |
| 硬件 | 串口指令新增 ACK 读取 + 超时重试 (500ms × 3) | `IUart.java`, `SerialPortManager.kt` |
| 可靠性 | 离线交易补报队列 + 周期重放 Worker | `OfflineQueueManager.kt`, `TransactionReplayWorker.kt`, `TransactionRepository.kt` |
| 安全 | 密钥健康监控，锁死刷卡通道 | `KeyHealthMonitor.kt`, `PaymentService.kt` |
| 广告引擎 | MD5 增量同步真正生效（原先只判断文件是否存在） | `AdSyncWorker.kt` |
| 稳定性 | 崩溃上报改为有界等待，不再被 `System.exit` 打断 | `DiagnosticManager.kt`, `MainActivity.kt` |
| 运营控制 | 设备合法性网关 (`devices.is_active`) + 远程 LOCK/UNLOCK 真正生效 | `DeviceAccessManager.kt`, `DeviceRepository.kt`, `RemoteCommandManager.kt`, `docs/supabase_full_schema.sql` |
| 可靠性 | Auth Token 持久化 (SharedPreferences, 50 分钟 TTL) + 直连请求指数退避 | `DeviceRepository.kt`, `NetworkUtils.kt` |
| 生产加固 | Release 包开启 `minifyEnabled` + `shrinkResources`，补齐此前缺失的 `proguard-rules.pro` | `app/build.gradle`, `app/proguard-rules.pro` |
| 测试 | 新增 18 个单元测试（ACK 帧解析 / 离线队列 / 密钥健康状态机） | `app/src/test/**` |

以上均已在本机用项目自带的 Gradle 9.5.0 + Android Studio JBR 实际跑通 `assembleDebug` / `assembleRelease` / `testDebugUnitTest` 验证，非纸面检查。

### 10.2 待实现功能 / 已知限制 (Roadmap / Known Limitations)
| 项目 | 说明 | 阻塞原因 |
| :--- | :--- | :--- |
| 真实支付网关 Webhook | `qr_payment_sessions.status` 只能由 service role 写入，但目前没有任何服务在监听支付宝/微信/Stripe 的支付回调并执行这次写入——扫码支付会话建好后永远等不到 `PAID` | 需要商户网关凭证与一个 Webhook 服务（Supabase Edge Function 或独立后端），本仓库/本环境无法提供 |
| PAX 密钥错误码核实 | `KeyHealthMonitor` 目前用字符串关键字 (`KEY`/`DUKPT`/`PIN PAD` 等) 猜测密钥失败，未对照真实 POSLink 集成文档 | 仓库内 `com.pax.poslink.*` 是本地占位桩，非厂商真实 SDK，无法验证真实错误码 |
| 串口 ACK Checksum 算法 | 当前实现为 `XOR(Header, Status)`，是合理占位，未与真实继电器板协议文档核对 | 同上，`com.pax.dal.IUart` 为占位桩，真实校验算法需继电器板厂商确认 |
| 控制板固件侧安全联锁 | 8.2 节要求的"心跳超时自动复位"需在继电器板固件中实现，App 侧无法验证 | 硬件固件不在本仓库范围内 |
| 集成测试覆盖 | 已有的 18 个测试均为纯逻辑单测；`ConfigManager` 三级降级、`PaymentService` 完整流程等仍缺集成测试 | 现有 `object` 单例 + 直接实例化 Ktor Client 的写法不便注入 Mock，需要先做依赖注入重构才能低成本补齐 |
| 仓库卫生 | `app/build/` 构建产物目录被历史提交进了 git（未被 `.gitignore` 排除），导致 `git status` 长期有大量噪音 | 需要人工确认后执行 `git rm -r --cached app/build` 并补充 `.gitignore`，本次未处理 |

---

## 11. 产品线分类与业务特征 (Product Line Taxonomy)

自 v2.27 起，系统正式确立以 **UPT (Unattended Payment Terminal)** 为核心的硬件矩阵，支持跨厂商 HAL 驱动下发。

### 11.1 业务矩阵概览 (The Matrix)

| 变体 (Flavor) | 核心场景 | **主力硬件** | 物理协议 | 资金流模型 | 关键技术特征 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **`wash`** | 自助洗车 | **Q3mini UPT** | Digit IO (Pulse) | 预付单扣 | **更正 2026-09-22（此前两版条目均已过时）**：出货经 `DigitIoAdapter` 直连 `WizarPosGpioProvider`，由 `DispenseEngine.dispense()` 对 Q3mini/IM30 UPT + `WASH` 场景自动选路，不再经 Console 串口；现场实测于 2026-09-18 在真机确认可出货，随后 2026-09-22 现场接线核实下游计时板实际接在 **Pulse 电路 PIN1**（非 Relay 电路 PIN6/7），代码已对应改为 `setPulseVoltage`/`triggerPulse`。物理接线/API 对照见 §13.2 与 `docs/wizarpos_upt_integration_spec.md` §1.1 |
| **`vending`** | 自动售货 | **Q3mini UPT** | **MDB** | 预付+确认 | ExtBoard 事件驱动模式（含 vend 应答），自动对账与库存同步 |
| **`parking`** | 智慧停车 | IM30 / Q3mini | Pulse / DI | 预付单扣 | 车牌识别集成预留，闸机抬杆脉冲控制 |
| **`ev`** | 新能源充电 | IM30 / Q3mini | **Modbus** | **预授权** | 实时电量 (kWh) 采集，支持 Nuvei 押金模式 |
| **`retail`** | 零售收银 | **Q1 / Q2** | Internal API | **有人值守** | 购物车逻辑，员工 ID 审计，手持扫码理货 |

### 11.2 工业控制 HAL 层标准化
*   **Digit IO (GPIO)**: `DigitIoAdapter` 已作为 `IDispenseAdapter` 接入 `DispenseEngine`（**更正 2026-09-22，此前条目误称"尚未接入"**）——Q3mini/IM30 UPT 上的 `wash` 出货现经此路，已真机验证（2026-09-18）。驱动的是 **Pulse 电路（PIN1，`portNum=0`）**，经 `ExtBoardDevice.setPulseVoltage`/`triggerPulse` 硬件计时下发（**更正，同日**：早前一版误用 Relay 电路 PIN6/7 的 `triggerRelayOn/Off`，现场接线核实后改正——Relay 电路是继电器线圈驱动端，跟下游计时板要的逻辑脉冲信号是两回事）。见 §13.2 与 `docs/wizarpos_upt_integration_spec.md` §1.1。
*   **MDB High-Level API**（**更正 2026-11-03：以下为早期记录，现行流程与应答方式见 §19**）: 采用 `pollEvent` 状态机接收 VMC 事件；`approveVend()`/`denyVend()` 已实装，经 `ExtBoardDevice.respondEvent()` 应答 VMC 的 vend 请求（此前版本完全缺失这一步）。**该应答机制未经官方 MDB 协议 PDF 或真机验证**。业务层经新增的 `IMdbController`/`WizarPosMdbController` 桥接层接入 `VendingViewModel`（仅 `WIZARPOS_Q3MINI` 机型启用，其余机型沿用 `MockMdbController` 模拟器）。
*   **Double-Stage Serial**: 串口通讯遵循 **Header-Body** 双段读取最佳实践，规避工业电磁干扰。

---

## 12. 未来演进路线 (v1.1 Roadmap)

### 12.1 边缘枢纽化 (EdgeNexus Integration)
未来版本将支持通过 **EdgeNexus (ESP32)** 网关实现“一控多”。

### 12.2 全球化对账 (Global Reconciliation)
*   **汇率引擎**: 支持跨国界多币种实时结算。
*   **统一看板**: CMP 支持对洗车、充电、售货业务的混合营收分析。

---

## 13. WizarPOS Q3mini UPT 全量集成方案 (WizarPOS UPT Integration)

针对无人值守机型 **Q3mini UPT**，系统采用了“支付分流、工控直连”的架构。

### 13.1 支付集成：PAYWizard Local Socket
GS-SSP 通过本地 Socket (`127.0.0.1:6666`) 调用预装的 **PAYWizard** 安全支付应用。
*   **协议规范**: **P3 (PayProtocol)**。采用 4-byte 大端序长度前缀 + JSON Payload。
*   **报文示例**: `{"transType": "SALE", "amount": "100", "orderNo": "..."}`。
*   **生产环境**: 支持通过 **Varsheet API** 远程注入 Nuvei MID/TID/Key。

### 13.2 硬件控制：三路并行 HAL
1.  **左路 (Digit IO)**: `DigitIoAdapter` 已作为 `IDispenseAdapter` 接入 `DispenseEngine`（**更正 2026-09-22，此前多条"尚未接入"/"走 Relay 电路"的记录均已过时**）——`DispenseEngine.dispense()` 对 Q3mini/IM30 UPT + `vertical_type == "WASH"` 自动选用 `DigitIoAdapter`，`wash` 出货实际经此路直连 **Pulse 电路（PIN1，`portNum=0`）**，非 Console 串口，也不是 Relay 电路（PIN6/7，2026-09-22 现场接线核实排除，见 §1.1 与 `docs/wizarpos_upt_integration_spec.md` §1.1 的完整 10-Pin 定义）。经 `ExtBoardDevice.setPulseVoltage(0)`/`triggerPulse(0, 0, 500, 500, 1)` 硬件计时下发，`voltage=0` 由现场实测 PIN1 待机 12V/高电平推得，非猜测。Relay 电路的硬件计时接口（`triggerRelay(port, onMs, offMs, times)`）仍保留在 `WizarPosGpioProvider` 里，留给未来真正要驱动继电器线圈的场景（如 EV 接触器、停车道闸）复用。
2.  **中路 (MDB Slave)**: 事件驱动状态机（`WizarPosMdbProvider.pollEvent`），用于对接售货机 VMC；已实装 `approveVend()`/`denyVend()`（经 `ExtBoardDevice.respondEvent()` 应答 VMC 的 vend 请求，此前完全缺失这一步）。**⚠️ 应答机制未经官方 MDB 协议 PDF 或真机验证**。业务层通过新增的 `IMdbController`/`WizarPosMdbController` 桥接层接入 `VendingViewModel`（仅 `WIZARPOS_Q3MINI` 机型启用，其余机型仍用 `MockMdbController` 模拟器）。
3.  **右路 (Console)**: **Port 6 (ID_SERIAL_EXT2)**。实装双段读取，用于第三方 HEX 板卡（`PulseCreditAdapter`/`SingleCommandAdapter` 等非 UPT 或非 WASH 场景走这一路，见 `DispenseEngine.dispense()` 选路逻辑）。

---

## 14. PAX UPTAPI 驱动架构 (PAX UPTAPI Driver)

针对 **PAX IM30/IM25**，系统从底层 DAL 升级为业务级 **UPTAPI**。

### 14.1 组件设计
*   **DigitalIOManager**: 封装对 IM30 后置 6-pin 接口的继电器控制。
*   **MDBManager**: 提供单例化的 MDB 总线访问，支持 Slave 模式。
*   **MiscManager**: 统一管理系统 SN、固件版本及休眠策略。

---

## 15. 云端对账与安全代理 (Cloud Reconciliation & Security Proxy)

为实现全链路财务闭环，系统在 Supabase 侧建立了 V3 安全代理。

### 15.1 V3 Signature 算法
为了保护 `AppSecret`，所有敏感请求均在 **Supabase Edge Functions** 中完成签名：
1.  参数升序排列 -> 拼接 `appSecret` -> **HMAC-SHA256** 哈希。
2.  CMP 前端仅通过 `wizarpos-proxy` 发起请求，不接触密钥。

### 15.2 业务闭环
*   **QueryOrder**: 针对“硬件 ACK 缺失”的订单，主动向网关核实真实成交状态。
*   **Varsheet API**: 管理员可在后台一键下发支付参数，实现零现场调试部署。

---

## 16. 可靠性与持久化加固 (Reliability & Persistence)

### 16.1 防掉电存储
*   **JSON Persistence**: 核心库存 (`inventory_v2.json`) 与订单 (`orders_v2.json`) 实时落盘。
*   **WorkManager**: 采用指数退避重试机制，确保断网期间的交易记录在恢复后自动重放补单。

---

## 17. 扫码点餐端到端流程 (Ourea Scan — QR Table Ordering, 2026-10-13)

顾客扫桌上的二维码，在手机网页上点菜；订单**先等店员确认**，店员在店内 Ourea（或 Iris）上接单后才进厨房、成为这桌的新一轮。表结构与 RPC 清单见 `docs/database_design.md` §5；测试方法见 `tools/scan-e2e/README.md`。

### 17.1 参与方

| 参与方 | 是什么 | 身份 |
|---|---|---|
| 顾客手机 | `web/ourea-scan`（Vite + React 网页，站点默认 `scan-order.si-sky.com`，Ourea 设置 > 桌台 / Cael 可配置） | 无需登录：桌台二维码里的 `qr_token`（128 位随机）就是凭证，只能看这家店的菜单、下这张桌的单、查自己下的单 |
| 店内终端 | Ourea（桌面收银）、Iris（手持），业务类型为 DINE_IN | 设备身份（§2.1.1），门店由服务端从 `device_auth_map` 取 |
| 云端 | Supabase：`dine` schema（不对外暴露，只能经 `public.scan_*` / `dine_*` 函数访问） | — |
| AI 点餐向导 | Edge Function `scan-assistant` | 同样以 `qr_token` 为凭证 |
| Cael | 管理桌台、打印台卡、换码；现场页**只读** | 门店成员 / `dine.manage` |

### 17.2 流程

```mermaid
sequenceDiagram
    participant P as 顾客手机 (Ourea Scan)
    participant DB as Supabase (dine)
    participant T as Ourea / Iris (桌台图)
    participant K as 厨房打印机

    P->>DB: scan_menu(token) → 店名、桌号、菜单（价格/加料/税率/售罄）
    P->>P: 选菜、选加料（必选/上限在页面上先校验）
    P->>DB: scan_submit_order(token, 菜品, 备注, client_ref)
    Note over DB: 服务端重新定价与校验：菜品属于本店且在售、未售罄、加料合法、数量 1–20；<br/>同一 client_ref 只算一单；每桌待处理 ≤ 3、10 分钟内 ≤ 8
    DB-->>P: 订单号 + 服务端算的小计/税 → 页面显示「等待店员确认」
    loop 每 4 秒
        T->>DB: dine_floor() 含待处理扫码单
    end
    DB-->>T: 新扫码单 → 横幅 + 提示音，桌台显示「QR n」
    alt 店员接单
        T->>DB: dine_accept_scan(id)（锁行，只能成功一次）
        DB-->>T: 开台（若没开）→ 订单成为该桌下一轮，返回小票内容
        T->>K: 厨房单（网络厨打 9100 / 不通则本机打印），标「扫码 QR」
    else 店员拒单
        T->>DB: dine_reject_scan(id, 原因)
    end
    loop 每 5 秒
        P->>DB: scan_orders(token, 本机记录的订单号)
    end
    DB-->>P: 「已送厨房」或「未被接受 · 原因」
```

### 17.3 关键规则与原因

*   **先确认、后进厨房**：扫码单不会自动进厨房。桌号可能扫错、顾客可能误点，菜也可能刚卖完，由店员把关。页面在店员接单前只显示「等待店员确认」，**绝不显示服务端没确认的成功**。
*   **价格以服务端为准**：手机只提交菜品 ID、数量、加料 ID 和备注；单价、加料价、税（按税率汇总、四舍五入一次，与 `SalesTax.kt` 同规则）都由 `scan_submit_order` 从 `products` 重新计算。手机页面上的税额只是预估。
*   **防刷与防重复**：每次提交带随机 `client_ref`，网络重试或连点只会生成一单；每桌待处理最多 3 单、10 分钟内最多 8 单，超出返回 `too_many_orders`。
*   **并发**：同一店多台终端会同时看到同一张扫码单。`dine_accept_scan` 锁行，只有一台能接单成功，另一台提示「已被其他终端接单」，不会重复出票。
*   **售罄**：三处都拦——手机菜单置灰、`scan_submit_order` 拒绝 `sold_out`；店员手动点菜时终端列表置灰、`dine_send_items` 也拒绝（2026-10-14）。
*   **顾客只看得到自己的单**：下单后订单 ID 存在手机浏览器的 localStorage（按桌台 token 分开），`scan_orders` 只返回「这张桌 + 这些 ID」的订单；换手机或清浏览器数据就看不到之前的单，但订单本身不受影响。
*   **二维码失效**：桌台停用或在 Ourea/Cael 里换码后，旧台卡立即失效，页面提示「二维码已失效，请找服务员」。
*   **AI 点餐向导**：只依据菜品资料（描述、成分、过敏原、饮食标签、辣度）回答，资料里没记录的过敏原明确说「未记录」，不编造；按顾客的语言回答；推荐的菜要顾客自己点「加入」才进购物车。每桌 10 分钟、每店每天有次数上限，问答全部记在 `dine.scan_chats`。
*   **付款**：扫码点餐不在手机上付款，吃完由店员在 Ourea / Iris 上按桌结账（可分单），付款记在 `dine.payments` 与 `transactions`。

### 17.4 失败与降级

| 情况 | 顾客看到 | 店内 |
|---|---|---|
| 二维码无效 / 桌台停用 | 「二维码已失效，请找服务员」 | — |
| 菜刚售罄 / 下架 / 加料不合法 | 具体提示（哪道菜），菜单自动刷新，购物车保留，可改后重提 | — |
| 提交太频繁 | 「请等店员处理后再点」 | 待处理单堆积，横幅提示 |
| 手机断网 | 提交失败提示，不会显示成功；恢复后用同一 `client_ref` 重试不会重复下单 | — |
| 终端断网 | 订单一直「等待店员确认」 | 离线横幅，恢复后自动补上待处理单 |
| 厨房网络打印机不通 | — | 自动改在终端本机打印 |
| 店里没有开着桌台图的终端 | 一直「等待店员确认」 | 没人接单；Cael 现场页能看到待处理单，但不能在 Cael 里接单（只读，见 v2.51） |

### 17.5 第二版：品牌与借鉴 (2026-11-08)

*   **品牌**：门店是主角（顶部 logo `organizations.logo_url` + 店名，没有 logo 用店名首字的金色方块），GoldSky 只在页脚落款「Powered by GoldSky Ourea」（金→蓝渐变）。颜色取自 logo：**金**＝要顾客动手和钱（主按钮、价格、合计；金底配深色字，白字对比度不够），**天蓝**＝信息和状态（进度、小海狸、提示）。Tailwind 色板在 `web/ourea-scan/tailwind.config.js`。
*   **小海狸**（`public/beaver/*.webp`，由 `docs/mascot` 转出）：加载眨眼、出错提醒、等店员确认拿点单板、送厨房比赞、AI 回答时思考、语音时倾听、搜不到菜时思考。
*   **菜单**：整页按分类连续排列，分类标签吸顶并随滚动高亮；搜索（菜名 / 译名 / 描述 / 配料）；有加料的价格带「⁺」；这台手机已点过的菜标「已点 ×n」；加号上显示购物车里的份数；点整行打开菜品页（大图、资料、加料、数量）。
*   **我的忌口**：顾客勾选过敏原（只存在手机上），含这些的菜标红「含花生」；没有过敏原资料的菜标「过敏原未标注」，不当作安全。
*   **订单进度**：每张单三步——已提交 → 店员确认 → 已送厨房；被拒显示原因。
*   **呼叫服务员**：加水 / 要买单 / 叫服务员。每桌同时只有一个未处理的呼叫（再按＝同一个），30 分钟内最多 6 次，顾客可取消；终端桌台图顶部琥珀色横幅「T2 桌呼叫：加水」+ 提示音，桌卡显示铃铛并呼吸发光，任一终端点「这就去」后所有终端消失、顾客手机显示「服务员已经在路上」。超过 30 分钟没人处理的呼叫视为过期，不再显示。
*   **菜品照片与译名**：Cael 菜品资料里上传照片（缩到 1200px JPEG，存 `ad-media/dish-photos/`，写 `attributes.image_url`）、填中文名 / 英文名（`attributes.name_i18n`）。顾客页右上角可切换中文 / English（存在手机上），选中语言有译名就显示译名，店里原名小字在下。
*   **没有照搬的**（第二版时）：顾客填名字入桌、整桌共享购物车（已在 §17.6 做了）；自助餐限量、开台控制、菜单时段（以后有客户要再做）；结账付款（已有 Nuvei 桌边付款，优先级靠后）。
*   **测试**：`web/ourea-scan/scripts/scan-e2e.mjs` 47 项（新增菜单字段与呼叫 15 项），`tools/scan-e2e/reset.sql` 也清呼叫。

### 17.6 整桌一起点 (2026-11-08)

*   **入口页**：门店 logo / 名称、「你的桌号是 T2」、选语言、名字（选填，同桌看得到是谁点的）。每台手机一个随机 guest id（存在手机上），每张桌只进一次入口页。
*   **首页**：这桌已有订单就先显示「这桌的点单」（等待确认 / 被拒的扫码单 + 账单上所有菜，按轮次，含店员点的），底部「继续加菜」「买单」；没点过就直接进菜单。
*   **共享购物车**（`dine.scan_cart_items`）：同桌所有手机加到同一个购物车，每行记着谁加的；谁都能改数量、清空；任何一人提交整车。每次改动 `dine.tables.scan_cart_rev` 加一，提交时带上手机看到的版本，不一致返回 `cart_changed`，不提交（防止把别人刚加、自己没看到的菜发出去）。6 小时没动的行作废；每桌最多 40 行、每行最多 20 份。手机每 4 秒同步购物车和整桌订单。
*   **提交**：`scan_submit_cart` 走原来的 `scan_submit_order` 服务端定价，订单记下提交人（`guest_name`），每道菜记下加的人（`items[].guest`，终端接单卡片显示）。
*   **直接进厨房**（每店，`dine.settings.scan_auto_kitchen`，Ourea 设置 > 餐桌，2026-11-08 起默认开，迁移 `2026-11-08_scan_auto_kitchen_on.sql`）：订单提交即标记批准（顾客手机上只有「已提交 → 正在送厨房 → 已送厨房」，没有店员确认这一步），开着桌台图的第一台终端自动接单、打印厨房单（与 Cael 批准同一条路径 `DineViewModel.acceptApproved`）。顾客手机只有终端真正接走后才显示「已送厨房」；店里没有终端开着桌台图时一直显示等待。
*   **测试**：`scan-e2e.mjs` 新增共享购物车 15 项；测试店菜品照片 `tools/scan-e2e/demo-photos.sql`（图片在 `web/ourea-scan/public/demo/`，Wikimedia Commons，出处见 `CREDITS.txt`，随扫码网站发布）。

---

### 17.7 一句话点菜与 AI 卡片 (2026-11-08)

*   **为什么**：扫码点餐已是标配，我们的差异是「小海狸当这桌的服务员」，而且只说菜单里真有的东西（业界趋势：AI 推荐 / 语音 / 按意图组织界面）。
*   **一句话点菜**（`web/ourea-scan/src/VoiceOrder.jsx`）：菜单顶部「说一句话点菜」卡片 → 大话筒（或打字）→ 语音转文字（Whisper）→ `scan-assistant` `order` → 小海狸的卡片列出各行（数量可改、可删）、「凉菜想要哪一道？」让顾客挑、「菜单上没有：…」、需要选口味的菜点「选口味」打开菜品页（说过的备注、数量、加料带过去）。只有「全部加入购物车」才写进整桌购物车（`scan_cart_add`）。再说一句会追加到同一张卡片。
*   **服务器把关**（`guide.ts` `checkOrder`，有单元测试）：只认菜单 id；售罄和编出来的菜进「没有」；不属于这道菜的选项丢掉；必选项模型不替顾客选（`needs_options`）；一个短语对应多道菜时只给候选，不猜。同一道菜可以出现两行（不同备注）。和问答共用限流（`scan_chat_allowed`），记录在 `scan_chat_record`，问题前缀 `[order]`。
*   **AI 卡片**（`src/ai.jsx` `AiCard`，`index.css` `.ai-card`）：小海狸说的、建议的内容统一用金→天蓝细边 + 左上角小海狸徽章 + 底部「来自本店菜单 · 小海狸」；店家定的内容（菜单、价格、订单状态）不用这个样式，顾客一眼分得清。AI 向导的回答也改用这张卡片。

### 17.7 一句话点菜与 AI 卡片 (2026-11-08)

*   **为什么**：扫码点餐已是标配，我们的差异是「小海狸当这桌的服务员」，而且只说菜单里真有的东西（业界趋势：AI 推荐 / 语音 / 按意图组织界面）。
*   **一句话点菜**（`web/ourea-scan/src/VoiceOrder.jsx`）：菜单顶部「说一句话点菜」卡片 → 大话筒（或打字）→ 语音转文字（Whisper）→ `scan-assistant` `order` → 小海狸的卡片列出各行（数量可改、可删）、「凉菜想要哪一道？」让顾客挑、「菜单上没有：…」、需要选口味的菜点「选口味」打开菜品页（说过的备注、数量、加料带过去）。只有「全部加入购物车」才写进整桌购物车（`scan_cart_add`）。再说一句会追加到同一张卡片。
*   **服务器把关**（`guide.ts` `checkOrder`，有单元测试）：只认菜单 id；售罄和编出来的菜进「没有」；不属于这道菜的选项丢掉；必选项模型不替顾客选（`needs_options`）；一个短语对应多道菜时只给候选，不猜。同一道菜可以出现两行（不同备注）。和问答共用限流（`scan_chat_allowed`），记录在 `scan_chat_record`，问题前缀 `[order]`。
*   **AI 卡片**（`src/ai.jsx` `AiCard`，`index.css` `.ai-card`）：小海狸说的、建议的内容统一用金→天蓝细边 + 左上角小海狸徽章 + 底部「来自本店菜单 · 小海狸」；店家定的内容（菜单、价格、订单状态）不用这个样式，顾客一眼分得清。AI 向导的回答也改用这张卡片。

### 17.8 这桌的菜单、点够不点多 (2026-11-08)

*   **入口页**（选填）：几位用餐（1–8+）、能吃辣吗（不吃辣 / 微辣可以 / 都可以），存在本机 `ourea_scan_party_<token>`；设置菜单里也能改。
*   **小海狸为你们配的**（`src/Plan.jsx` `TablePicks`）：知道人数后菜单顶部出现 AI 卡片，`plan` `start` 给出第一轮（每行单独「加入」、「全部加入」、「换一换」、可关掉）。这桌还没点过时自动配，点过了只显示一行邀请。结果和「已加入」存在本标签页，刷新不重复加。
*   **点够不点多**（`EnoughCheck`，购物车里）：`plan` `enough` 把已点（结账单上的 + 等待中的扫码单）和购物车一起按人数判断，给「够了 / 还差一点 / 有点多」；只有「还差一点」才推荐，「有点多」要说出减哪道、减几份。和业界加点推销相反：帮顾客点得刚好。购物车变了显示「再看看」。
*   **份量规则只有一条**（`guide.ts` `PORTION_RULE`），配菜和检查共用，避免前后矛盾：一碗面 / 一份饭 / 一盘饺子 = 一个主食；N 人 N 个主食，4 人以上 N-1 个主食加一个凉菜也算够。
*   **服务器硬性把关**（`checkPlan`，有测试）：过敏原命中的菜去掉；「不吃辣」去掉辣度 ≥ 2 的菜；过敏原未标注的菜标 `allergens_unknown`（手机显示「过敏原未标注」）；「还差一点」补的总份数不超过人数 − 1。回答语言跟页面选的语言（`T.locale`），不是手机系统语言。
*   实测（E2E 店，Groq gpt-oss-120b）：4 位不吃辣 → 凉菜 + 2 面 + 1 饺子 + 4 可乐；同一桌检查为「够了」；4 位 1 碗面 → 「还差一点」补 2–3 份；2 位 7 份主食 → 「有点多」并说减哪道。

### 17.9 店主能看到顾客问了什么 (2026-11-08)

*   **为什么**：别家只知道卖出了什么；我们还知道顾客想要什么、问了什么（AI 方案第 3 步）。
*   **记录**：`dine.scan_chats` 新增 `kind`（ask 问答 / order 一句话点菜 / plan 配菜与够不够）、`product_ids`（小海狸推荐或听到的菜，只有真实菜单 id）、`missing`（顾客要但菜单上没有或已售罄，原话）。`scan-assistant` 三个动作都写这些字段。
*   **小海狸（Apex）工具 `guest_questions`**（`apex_tool_guest_asks`）：某段日期的提问数、语音点单数、配菜次数、语言分布、话题（过敏、素食、清真、无麸质、辣、小孩；饮食类同时给出菜单上标注了几道菜）、被问到的菜 vs 卖出份数（以及有没有照片）、菜单上没有的东西、最近 40 条原话。店主问「顾客最近在问什么」「菜单缺什么」时用，并给出具体建议（加菜、标注饮食、补照片）。
*   **固定规则提醒**（`apex_alerts_for`，最近 7 天，不用模型）：`guest_missing` 同一样菜单上没有的东西被要了 2 次以上；`guest_diet` 素食 / 清真 / 无麸质被问了 3 次以上，而菜单上一道标注的菜都没有。Ourea / Iris 的小海狸举牌、Cael 小海狸页都会显示，点一下就问小海狸详情。
*   话题用中英法阿关键词匹配（`dine.guest_topics`）；「龙虾」和「lobster」暂不合并。

### 17.10 法语、阿拉伯语与菜品讲解 (2026-11-08)

*   **为什么**：门店都在加拿大，顾客和店主里有讲法语、阿拉伯语的（见 memory「Customers in Canada, multilingual」）。
*   **页面文字**：全部移到 `src/i18n.js`（zh / en / fr / ar，各 204 条，键完全一致；过敏原、饮食标签也有四种）。语言 = 入口页 / 设置里选的，否则手机语言，否则英语。小海狸在法语里叫 Castor，阿拉伯语里叫 القندس。
*   **从右到左**：阿拉伯语时 `<html dir="rtl" lang="ar">`；页面里的左右间距 / 位置 / 对齐全部改成 Tailwind 的 start / end（ms/me/ps/pe/start/end/text-start/rounded-es…），箭头图标 `rtl:rotate-180`；字体加 Noto Sans Arabic。新代码不要再写 ml/mr/pl/pr/left/right。
*   **小海狸讲解菜品**：菜品页按钮 → `scan-assistant` 动作 `explain`（product_id, lang）→ 这道菜在该语言里的名字 + 2–4 句「是什么、什么味道、怎么吃」，用 AI 卡片显示。只用店家给的事实说过敏原和饮食标签；店家没写的一律说「通常」，过敏原未标注就提醒问服务员。结果存 `dine.dish_notes`（菜 + 语言，`facts_hash` = 菜品事实的哈希，菜改了自动重写）；命中缓存不调模型、不占限额（实测 0.18 秒）。
*   回答语言：配菜、够不够、一句话点菜都跟页面语言（`T.locale`）；问答跟顾客最后一句话的语言。

### 17.11 一个小海狸 (2026-11-08)

*   **为什么**（店主）：点菜的小海狸和提问的小海狸应该是一个；形式用「一句话点菜」那种（大话筒 + 一张卡片），不要聊天气泡。
*   **页面**（`src/VoiceOrder.jsx`）：菜单顶部「跟小海狸说」卡片和右下角「小海狸」按钮打开同一个窗口。点菜 → 菜加到卡片上（改数量、「哪一道？」、选口味、全部加入）；提问 → 回答和可加的菜显示在卡片上方，卡片上已有的菜不动。最近 3 轮对话随请求带上，「那就来两份」能接上。
*   **服务器**（`chat`）：先用一个很短的提示词判断 order / ask / both（`intentPrompt`，不带菜单），再调用点菜提示词（`orderPrompt`，推理强度 medium）和 / 或问答提示词（`systemPrompt`）；both 时两个并行，回答在前、点菜确认在后。点菜回复只确认点了什么，不回答问题；只把最新一句里点的东西放进 lines（之前的已经在卡片上）。
*   **试过但放弃**：一个提示词同时管点菜和问答 → 模型编造过敏原、把可乐配成水、英文问题中文回答（2026-11-08 实测）。
*   **成本**：每句话 2 次模型调用（both 时 3 次），Groq 免费额度下连续几句会「小海狸有点忙」；正式上线前换付费档或 Haiku（见 memory apex-model-tier）。旧的 `ask` / `order` 动作保留给还没更新的页面。

### 17.12 场景测试：西餐店与 Kanata 土耳其烤肉店 (2026-11-09)

*   **店**：`ZZ 西餐测试 Western Grill`（`e2e5ca01-…`，QR `west…NN`，20 道：熟度 / 配菜必选、无麸质、素食、售罄甜品、儿童餐、酒，英文名 + 法 / 中译名）；`ZZ Kanata 土耳其烤肉测试 Döner House`（`e2e5ca02-…`，QR `kbab…NN`，17 道：清真、肉类 / 主食必选、辣酱、双人拼盘、售罄甜品，土耳其名 + 英 / 阿 / 中译名）。不用真实店名和菜单。`bind-emulator.sql` 支持 `store=western|kebab`。建店时售罄要在插入后再设 `stock_qty`（库存触发器先记流水）。
*   **西餐店结果**：熟度 + 配菜 + 加料都对上，两个汉堡分两行；售罄的焦糖布丁进「没有」；法语点单；两人四份主食 →「有点多，减一个汉堡」；Poutine 给中文顾客讲解清楚。
*   **土耳其店全流程**（阿拉伯语顾客，Ourea 模拟器 + 假打印机）：入口页 3 位不吃辣 → 配菜（无 Adana）→ 全部加入（必选项的菜打开菜品页）→ 阿拉伯语补点 → 坚果过敏提问 → 够不够 =「够了」→ 下单 → 3 秒「在去厨房的路上」→ Ourea 自动接单、打厨房单 → 手机「在厨房」→ 呼叫加水 → Ourea 横幅「这就去」→ 手机「服务员在路上」→ 账单（未开通手机支付，请付服务员）→ Ourea 10% 小费、现金 $100 找零 $11.54 → 桌台空闲。
*   **修复**：
    1. 份量规则改成不分菜系（`PORTION_RULE`：汉堡 / 牛排 / 意面 / 卷饼 / Pide / 套餐盘都算主食，双人拼盘算 2，前菜 = 开胃菜、汤、沙拉、Meze）。
    2. 问答回答语言跟提问语言（英文问题曾被答成法语）。
    3. AI 推荐的菜有必选项（熟度、肉类、配菜）时一律打开菜品页确认，AI 选的先填好，不直接加；「全部加入」先加不用选的，再开第一道要选的；菜品页加入后卡片也打 ✓。
    4. 回答混进别的语言（阿拉伯语回答里出现中文）→ 服务器检查（去掉菜名后的文字），重答一次（`mixedScript`）。
    5. 给模型的菜单把过敏原代码写成词（tree_nut → tree nuts），顾客不会看到代码。
    6. 厨房单 GBK 打不出的字母去掉重音（Döner → Doner，Şiş → Sis），不再打成「?」（`NetworkKitchenPrinter.printable`，有测试）。
    7. 入口页的人数带到账单（`dine.scan_orders.guests`，`scan_submit_cart` 新的可选参数 `p_guests`，`dine_accept_scan` 开账单用它、已开的取大值）。
    8. 小海狸卡片里的菜名用顾客语言的译名（`dishName` 移到 `i18n.js`）。
*   **限流**：免费额度下连续几句仍会出现「小海狸有点忙」（每句 2–3 次模型调用）。

## 18. Aegis Nexus 中央多工位洗衣中控终端与 EdgeNexus 边缘网关 (Aegis Nexus Central Laundromat Kiosk & EdgeNexus Integration, 2026-10-14)

针对商业自助洗衣房（Laundromat）或多机共享洗衣场景，系统引入了 **`app:aegis-nexus` (Aegis Nexus)** 中央多工位收费中控终端与 **`gs-EdgeNexus` (EdgeNexus™)** 边缘硬件网关协同架构。实现**一台收费终端（如 WizarPOS Q3mini / 触控平板）通过边缘网关统一纳管 10 台洗衣机/烘干机**。

### 18.1 架构拓扑与分工
*   **Aegis Nexus (`app:aegis-nexus`)**: 
    *   作为中央收费终端（Central Kiosk App），提供全屏触控 UI。
    *   顾客在屏幕上选择工位（如 `Bay #3`）、洗涤程序，并通过 Nuvei / PAYWizard / Interac 完成无现金支付。
    *   支付成功后，向 Supabase 云端下发控制指令，或直接与本地 EdgeNexus 网关进行通信。
*   **EdgeNexus (gs-EdgeNexus)**:
    *   部署在边缘的硬件网关（基于 ESP32 固件），通过串口、Modbus 或 USB 直连多路物理继电器板（Relay 1 ~ 10）。
    *   轮询云端 `device_commands` 表或接收网关信令，物理闭合对应工位的继电器，输出 12V 脉冲驱动洗衣机启动。
*   **云端协同 (Supabase / CMP)**:
    *   通过 `devices`、`transactions`、`device_commands` 和 `products` 表实现全链路状态同步、设备心跳（Heartbeat）与混合营收对账。

### 18.2 Aegis Nexus 功能矩阵与 UI/UX 界面设计规范
遵循自助服务终端（Kiosk）的行业最佳实践（如 ESD / CSC 现代洗衣中控标准），Aegis Nexus 的界面与功能设计规范如下：

#### A. 核心功能矩阵 (Core Features)
1.  **多工位实时矩阵看板 (Multi-Bay Floor Plan & Status Grid)**:
    *   全屏展示所有 10 台机器的实时物理状态（`Available / 空闲`、`Running / 洗涤中` 带剩余倒计时、`Done / 已完成`、`Out of Order / 故障`）。
2.  **极简触控交互流 (Frictionless Touch Workflow)**:
    *   `点击工位` ──► `选择洗涤档位 (Normal / Heavy / Delicate)` ──► `选择支付方式 (Interac Flash / Apple Pay / Card)` ──► `刷卡成功` ──► `自动触发硬件脉冲启动`。
3.  **高级管理员/运维模式 (Technician Mode)**:
    *   密码保护的后台管理面板，支持手动对单个工位（Relay 1 ~ 10）进行脉冲点动测试（Pulse Test）、查看本地交易流水及重连 EdgeNexus。

#### B. UI/UX 视觉与交互规范 (UI/UX Best Practices)
1.  **高对比度工业级触控 UI**:
    *   针对洗衣房环境光线复杂设计，采用大号触控按钮（最小尺寸 64dp），确保老年人或视力不佳者也能轻松点击。
2.  **状态语义色彩 (Semantic Color Coding)**:
    *   🟢 **翡翠绿 (Emerald)**：空闲可用 (Ready)。
    *   🔵 **靛蓝色 (Indigo)**：运行中 (Running, 带动态进度环)。
    *   🟠 **琥珀色 (Amber)**：洗涤完成，请取衣 (Finished / Please Unload)。
    *   🔴 **玫瑰红 (Rose)**：故障报修/维护中 (Out of Order)。
3.  **无感支付引导 (Contactless Payment Guide)**:
    *   支付等待状态下展示动态 NFC 感应动画，提示 `Please tap, insert or swipe card on terminal`，降低顾客操作焦虑。

---

## 19. Aegis Vend：MDB 售货机流程 (Aegis Vend — MDB Vending Flow, 2026-11-03)

`app/aegis-vend` + `feature/vending`。终端在 MDB 总线上是**刷卡器（Cashless 从机）**，售货机（VMC）是主控：顾客在售货机键盘上选货，终端只收钱并回复"批准 / 拒绝"，出不出货由售货机决定。MDB 协议里没有"刷卡器让机器出某个货道"的命令，所以终端选货只能做成展示模式（§19.7）。代码：`VendingViewModel`（状态机）、`WizarPosMdbController` / `WizarPosMdbProvider`（板子）、`VendPayment`（钱）、`VendRecovery`（重启恢复）、`OrderRepository` / `VendingSyncWorker`（记账上云）。测试方法与模拟售货机见 `docs/vmc_simulator.md`。

### 19.1 开机准备
1. 打开 MDB 板（`ExtBoardDevice`，固件 v14），顺序同 WizarPOS demo：`setCashlessAddress` → `setConfigStateCheck(false)` → `enableAutoBeginSession(0, 0)`（关闭）→ `setConfig` 币种 CAD（124；板子重启会忘，**每次打开都设**）→ `startLoop` → `pollEvent` / `respondEvent`。
2. 同步设备身份（`sync_device_identity`），从 Cael 拉配置（技术员 PIN 等，`ConfigManager` 云端 → 缓存 → 内置三级降级）。
3. 跑 `VendRecovery`：上次没做完的交易退还（§19.5）。
4. 每 10 秒看一次售货机在不在线；不在线、或被 Cael 远程锁定（`DeviceAccessManager`），屏幕「暂停服务」，顾客无法开始。

### 19.2 两种购买方式

**按机器设置**（技术员面板「购买方式」，存在本机，2026-11-03）：`PurchaseFlow`
*   **两种都可**（默认）：空闲屏有 START，并提示「或先在售货机上选」。
*   **只先刷卡**：空闲屏只有 START；没刷卡就在售货机上选货 → 拒绝该次出货，提示「请先在本机点 START，再到售货机上选」（`Reason.START_FIRST`，未扣款）。
*   **只先选货**：空闲屏没有 START，显示「1 在售货机上选货 · 2 在本机点 PAY 刷卡 · 价格会显示在这里」；售货机发来价格后进入付款画面。
*   大屏（Aegis Vend Screen / 第二显示）的空闲画面随之变化（`VendScreenWire` 带 `flow`，旧终端不带时按「两种都可」）。

**A. 先刷卡（空闲屏 START）**

| 步骤 | 顾客 | 终端 / 系统 |
|---|---|---|
| 1 | 点 START，刷卡 | 预授权（PreAuth）冻结 **$10**（`SESSION_LIMIT_CENTS`；VMC 模拟版 $0.10），不是扣款 |
| 2 | — | 获批：向售货机开始会话（Begin Session，额度 $10），屏幕倒计时 **60 秒**（`SESSION_MS`） |
| 3 | 在售货机上选货 | 售货机发 Vend Request（价格、货道） |
| 4 | — | 未超额度且未售罄：批准出货，屏幕「出货中」 |
| 5 | 取货 | 售货机报 Vend Success → 按**实际价格**完成预授权（AuthCompletion）；会话由售货机结束（SESSION COMPLETE → 板子回 END SESSION，终端不发任何事件） |

**B. 先选货（直接在售货机上按）**

| 步骤 | 顾客 | 终端 / 系统 |
|---|---|---|
| 1 | 在售货机上选货 | 终端显示货道和价格，等 **60 秒** |
| 2 | 点 PAY，刷卡 | 按价格直接消费（Sale） |
| 3 | — | 获批：批准出货，「出货中」 |
| 4 | 取货 | Vend Success，记已付款 |

### 19.3 异常处理（原则：不出货就不收钱）

| 情况 | 处理 |
|---|---|
| 卡被拒 | 拒绝出货，「未扣款」 |
| 支付程序无回应 | 当作未付；若其实已扣，下次启动由 `VendRecovery` 撤销 |
| 先刷卡后 60 秒没选货 | 结束会话（发 VEND_CANCEL，见 §19.6），释放预授权（AuthVoid，被拒则撤销 Reversal，§20） |
| 先选货后 60 秒不付款 | 拒绝这次出货，回空闲 |
| 选的货超过额度 | 拒绝，释放预授权，「超出限额」 |
| 售罄 | 拒绝，「售罄」 |
| 顾客点终端 CANCEL | 结束会话 / 拒绝出货，释放预授权 |
| 顾客在售货机上取消（VEND_CANCEL） | 板子按 demo 回 VEND_CANCEL（result 0）；终端结束会话，有钱就退；出货中则等售货机结果 |
| 出货失败，或 30 秒没结果（`DISPENSE_TIMEOUT_MS`） | 释放预授权 / 撤销消费，「出货失败 · 未扣款」；Vend Failure 后会话同样由售货机结束 |
| 付款过程中屏幕已切走 | 获批的钱立即撤销 / 释放 |
| 撤销或退款本身失败 | 记为 PAID / FAILED 上报 Cael，人工退款 |

结果画面停 6 秒回空闲。批准 / 拒绝按 WizarPOS demo 发新的 `MDBEvent`（批准 eventResult 1 带请求金额；拒绝 -1，金额 0）。扣款金额只在 VEND APPROVED 的 `eventAmount` 里（WizarPOS 2026-11-05：Begin Session 不带金额）。

### 19.4 屏幕与外围
*   **语言**：英 / 法切换，回空闲恢复英文。
*   **界面风格**（2026-11-03）：所有顾客界面（终端、大屏、展示模式）与 VIP 页面一致——近黑底 + 暖光渐变、深色卡片、金色 `#FFB800` 为唯一操作色、绿色为完成；粗体大字（终端最小 20sp，无小字），每屏一句主文案、至多一句副文案，不放说明文字。配色在 `feature/vending/.../ui/theme/Color.kt`。
*   **四角留空**：四边各留 24dp（展示模式 20dp），角上不放任何东西（圆角屏、技术员四角点按、系统底角标签）；测试 / DEMO 标识为居中小条。
*   **动画与文字一致**（`ui/components/VendAnims.kt`）：PAY BY CARD / TAP YOUR CARD / 价格页 = 卡片落到读卡器、亮起感应波；CHOOSE ON THE MACHINE / CHOOSE YOUR ITEM = 售货机键盘逐键按下（会话页旁边是倒计时圈）；DISPENSING = 商品落入取货口；TAKE YOUR ITEM = 对勾逐笔画出；未扣款 = 「!」弹出。
*   **语音**：每个主界面的文字以一句话播报三遍（`TtsManager.speakRepeated`），随中英 / 法切换语言（fr-CA）。结果页之后回到空闲 / 宫格不播报，免得打断结果的三遍；锁定、启动、技术员面板不播报。
*   **广告**：空闲 3 分钟播 Cael 广告；付款 / 出货中不播。广告播放时售货机发来价格，Vend 自动回到前台（只在进入价格画面那一刻，绝不盖住支付程序的读卡画面）。
*   **成为 VIP**（2026-11-03，复用 Wash）：空闲屏底部横幅「★ BECOME A VIP · UP TO N% BONUS」（N = 门店充值方案里最高的赠送比例；门店没有方案或取不到时不显示），点开是 Wash 同一个 `VipActivity` / `VipPurchaseFlow`：选方案 → 新卡（可留手机号）或扫码充值 → 刷卡 → 服务器入账 → 数字会员卡。
*   **其他页面在前时暂停 MDB**：VIP 页面、技术员的系统检查 / 支付测试打开期间（`VendingViewModel.setAway`），售货机的选货请求一律拒绝，回到 Vend 后恢复——价格不会藏在别的页面后面，读卡器也不会被抢。
*   **技术员面板**：仅空闲时；四角（5 秒内）+ 门店 6–8 位 PIN（Cael 终端配置）。MDB 状态、系统检查、支付测试、本机角色、销售模式。
*   **大屏**：本机角色「主机（带大屏）」时，状态经 Realtime Broadcast 同步到 Aegis Vend Screen（见 CLAUDE.md / `docs/vmc_simulator.md`）；「单机」不发送。
*   **远程**：Cael 锁定、同步配置、调到前台；心跳。

### 19.5 记账与恢复
*   每笔在**问卡之前**先写本地日志（`orders_v2.json`，状态 PENDING），崩溃不丢账。
*   结束后由 `VendingSyncWorker` 上云：付款状态（PAID / VOIDED）、出货状态（SUCCESS / FAILED）、卡品牌 / AID / BIN。
*   被拒、或预授权已释放（没扣钱）：删除，不留记录。
*   重启时（`VendRecovery`）：预授权一律释放；消费一律撤销；不成的上报人工处理（自助版没有 Refund，§20——代码里的 refund 兜底在 Nuvei 自助版上不会成功）。

### 19.6 MDB 会话：已澄清 / 待现场确认
**WizarPOS 第三次答复（Maggie，2026-11-05，对照 MDB 4.3「Example Vend Session #1」）已澄清：**
*   正常结束：售货机发 **SESSION COMPLETE (0x04)**，刷卡器回 **END SESSION (0x07)**，回到 Enabled。这一步由板子完成，SDK 没有对应事件；终端在 Vend Success / Failure 之后**什么都不发**（2026-11-05 已改，此前会多发一个 VEND_CANCEL）。
*   **VEND_CANCEL (0x01)** 是售货机在 Vend Request 之后、批准 / 拒绝之前取消本次选货的命令，刷卡器回 VEND DENIED 回到 Session Idle。**SEL_DENIED** 是刷卡器在 POLL 应答里拒绝选择，两者都不是结束会话的命令。
*   **BEGIN SESSION 不带金额**，只表示刷卡器准备好、售货机进入 Session Idle；扣款金额在 VEND APPROVED 的 `eventAmount` 里。我方 Begin Session 里填的额度被忽略，无影响。

**仍待确认：**
1. 刷卡器主动结束自己开的会话（先刷卡后没人选货、超时或按 CANCEL）——MDB 里是 SESSION CANCEL REQUEST（POLL 应答 0x04）。终端目前发 `TYPE_VEND_CANCEL`（WizarPOS 第一次答复：板子转成 Session Cancel），需 WizarPOS 确认或用 MDB232 盒子 + sniffer 在线路上核实。
2. 先刷卡全流程尚未与**真实售货机**跑通；目前只在模拟售货机 + 真卡 $0.10 上测过。预授权释放与 Interac 的限制见 §20。

### 19.7 销售模式：终端选货（展示）
技术员面板「销售模式」可切到「终端选货（展示）」（`ShowcaseViewModel` / `ShowcaseScreen`，2026-11-03），给潜在客户展示以刷卡机为中心的售卖方式；**真实站点一律用 MDB**。
*   6 宫格，一屏 3×2，多的向上滑；每格编号 = Cael 商品属性 `attributes.slot`（终端配置 → 产品 → 行业「售货机 (VEND)」→ 货道号），未填按 01、02…；按货道号自然排序。店里没有 VEND 商品时显示内置样品（VMC 模拟版 $0.10）。
*   选货 → PAY → 刷卡：**真实授权后立即撤销**，不扣款、不出货；顶部常驻 DEMO 提示条。绝不做假批准（253 事件）。撤销失败按 PAID / FAILED 上报人工退款；中途崩溃由 `VendRecovery` 撤销。
*   展示模式开着时 MDB 销售暂停（售货机的选货请求一律拒绝），切回「MDB 售货机」恢复。
*   2026-11-03 在 255 实测：Mastercard $0.10 获批 → Nuvei 撤销获批，云端无记录。

### 19.8 VIP 会员码付款（2026-11-03）
*   **开关**：Cael 终端配置 → 支付方式（`settings.payment_method_mode`，与 Wash 同一项）：0 刷卡 + 扫码、1 仅刷卡、2 仅扫码。终端在加载配置时读取。
*   **先选货**：价格页显示 PAY 与 SCAN VIP 两个按钮（仅扫码时只有 SCAN VIP）→ 扫会员码（30 秒）→ `resolve_vip_card_uid_by_qr` → `vip_deduct(卡, 价格, 单号)` 扣余额 → 通知售货机出货 → 成功页显示余额。
*   **先刷卡**：空闲屏 START 与 SCAN VIP 并排 → 扫码 → 查卡（`get_vip_card_by_uid`）→ 以 min(余额, $100) 开会话，不预扣 → 售货机发来价格时才 `vip_deduct` → 出货。余额不够这件：拒绝出货，显示「LOW VIP BALANCE」。
*   **不出货就不扣钱**：出货失败 / 超时 / 期间取消 → `vip_refund(卡, 单号)` 把这一单扣的钱原样退回卡里（每单只退一次）。扣款时网络不明 → 立即按单号退一次（没扣到就无事）。单子在扣款前写入本地流水；崩溃后由 `VendRecovery` 退回，网络不通时下次启动再试。
*   **数据库**（`docs/migrations/2026-11-03_vip_deduct_refund.sql`）：`vip_deduct` / `vip_refund`，`vip_card_ledger.source_ref = 单号`，kind 新增 `REFUND`；同一单号重复扣款只扣一次。Wash 仍用 `deduct_vip_balance`。
*   **记账**：交易 `payment_method = VIP_CARD`、`vip_card_uid`、`entry_mode = QR`，与 Wash 相同。
*   **六宫格展示模式**：选货后 PAY 旁边有 VIP 按钮 → 扫码 → 真实扣款 → 显示出货 3 秒 → 立即 `vip_refund` 退回（等同刷卡演示的撤销）；退回未确认时留给 `VendRecovery` 下次启动再退。
*   **终端类型**：Vend / Wash / Timer 每次启动（Wash 报 WASH，Timer 报 TIMER）（`sync_device_identity` 之后）调用 `device_set_vertical`，把自己那一行的 `devices.vertical_type` 改成本 App 的类型（`docs/migrations/2026-11-03_device_set_vertical.sql`；只能改自己，只接受 WASH/VEND/TIMER/EV/LAUNDRY）。起因：255 从 Wash 改装成 Vend 后仍是 WASH，发布「刷卡 + 扫码」被当成旧版洗车机拦下。

## 20. 自助终端的支付能力：PAYWizard 自助版 + Nuvei (Unattended Payment Capabilities, WizarPOS Confirmed 2026-11-05)

Q3mini UPT 上的收单程序是 PAYWizard 自助版（UnAttend）+ Nuvei SmartPay，Aegis 全系（Wash / Timer / Vend / Flex）都受下面这些限制。来源：WizarPOS 正式答复（2026-11-05 20:28、20:42）+ 255 实测。

### 20.1 能做什么

| 交易类型 | 自助版 + Nuvei | 实测（255，2026-11-05） |
|---|---|---|
| Purchase（消费） | ✅ | Wash / Flex 日常使用 |
| PreAuth（预授权） | ✅ | 5¢ / 8¢ / $8.00 获批，BatchNum 000000（不进批次） |
| AuthCompletion（预授权完成，含部分完成） | ✅ | 8¢ 预授权按 1¢ 完成获批，进批次 |
| Reversal（撤销）**消费或预授权** | ✅ 替代 Void | 撤销 5¢ 预授权：`00 REVERSAL_SUCCESS`，走主机，不用刷卡，约 5 秒 |
| Reversal **预授权完成** | ❌ | `-191 Original transaction not found`（WizarPOS：完成交易不支持撤销） |
| AuthVoid | ❌ | `FF transType not supported` |
| Refund（退款） | ❌ 只有有人值守版（Attend）有 | `FF transType not supported`，本地 1 秒内返回，不连主机 |
| Deferred（离线刷卡） | ❌ Nuvei 不支持 | 未测 |

### 20.2 规则
*   **撤销只对"消费"和"预授权"有效，且要在批次关闭前**（Wash 每天 03:30 关批次）。请求里必须带原交易的 OriTransId（以及 Trace / Invoice / RRN）；不带时 PAYWizard 会在屏幕上弹框要人手动输入——自助机上不允许出现，终端缺编号时直接拒绝发送。
*   **预授权一旦完成就退不了**：既不能撤销，也没有退款。只能在 WizarPOS 商户后台退款，或找 Nuvei。
*   **批次关闭后的消费同样退不了**（没有 Refund）：商户后台处理。`IPaymentProvider.voidOrRefund` 里的 refund 兜底在自助版上永远失败（无害，1 秒内返回）。
*   **释放预授权 = 撤销**：先试 AuthVoid（别的收单行可用），被拒再发 Reversal——**绝不发 Refund**（预授权本来没扣钱，退款等于白给）。Flex / Vend 均已如此（2026-11-05）。
*   **Interac**：预授权有效 **2 小时**，过时自动释放；**部分完成后剩余额度 7–10 天才释放**——借记卡占用的是顾客银行账户里的真钱。
*   **Nuvei Attend（有人值守版）** 有 Void / Refund，但它是收银台流程，不用于自助机。

### 20.3 由此得出的产品决策
*   **固定价格的商品用 SALE（直接消费）**：出货失败当场撤销全额，Wash 已长期验证。预授权只留给真正按量收费的场景（称重、计时、充电），并事先说明 Interac 部分完成的 7–10 天占用。
*   **远程撤销（Cael）只在当天、批次关闭前、且原交易是消费时有效**；预授权完成后的交易终端直接拒绝，提示到商户后台退款。
*   **对账 ID**：PAYWizard 的 TransID 是终端本地流水号（= Trace），不是全局唯一；唯一标识用 InvoiceNum（12 位）+ RRN + BatchNum + MID/TID。每笔获批交易的完整返回（卡号脱敏）存进 `transactions.acquirer_response`（按 TransType 分键，`docs/migrations/2026-11-05_acquirer_response.sql`），Cael 交易记录「详情」可看。
*   离线刷卡（Iris / Ourea 的 Deferred）在 Nuvei 门店不可用。
*   **事故记录**：FLX-1793915920480，$8.00 预授权完成（测试本应 $0.10：旧的模拟器页面没带扣款金额，已加服务器校验）。终端撤销 -191、退款 FF，只能商户后台退（RRN 000074，Invoice 396493916009）。

## 21. Aegis Flex：刷卡在本机、出货在合作方机器 (Aegis Flex — Pay Here, Partner Dispenses, 2026-11-05)

`app/aegis-flex` + `feature/flex`（包 `com.goldsky.ssp.aegis.flex`，从 Aegis Vend 复制，去掉 MDB / 大屏 / VMC 模拟）。顾客在终端上选、在终端上付，**合作方自己的控制器**负责出货。首个线索：Outdoor Vend（Alberta）户外柴火售卖机，控制器是 InHand EC3320，1 / 2 / 3 捆三个套餐。

### 21.1 与控制器的接口（`docs/partner/flex_controller_api.md`，英文，可直接发给合作方）
*   局域网 HTTP，终端是客户端；地址和 Bearer token 每台终端单独设置（技术员面板，或 Cael 远程 `SET_CONTROLLER`）。v1 用 HTTP，不用 socket。
*   `GET /flex/v1/status`：每 10 秒一次，3 秒超时。`ready=false` 或连不上 → 整机「暂不可用」。可选 `sold_out: ["3"]`：这些货道变灰显示 SOLD OUT 不能买，其余照常；全部售罄 = 暂不可用。
*   `POST /flex/v1/dispense`：付款获批后发送（order_id、product_id、slot、quantity、amount_cents、payment_flow、deadline_ms = 现在 + 90 秒）。控制器**交接完成后**再回答；终端等到 deadline + 10 秒。只有对同一 order_id 明确回 `DISPENSED` 才留下这笔钱，其余（FAILED、HTTP 错误、超时）一律退还。
*   PREAUTH 时控制器可回 `amount_cents` 表示实际扣多少：终端限制在 0 到预授权金额之间（不会多扣），不给 = 全额，0 = 释放。
*   未设置控制器（`NotConnected`）：顶部 TEST 条，每笔获批立即撤销。

### 21.2 两种收款方式（每台终端，技术员面板 / Cael「收款方式」）
*   **SALE（推荐，固定价格套餐）**：直接消费；没出货 → 撤销全额（`voidOrRefund`）；撤销也失败 → PAID / FAILED 上报 CRITICAL，人工退款。
*   **PREAUTH**：按套餐价预授权（屏幕标「UP TO」、付款页「HOLD $x」、提示「这是预授权不是实际价格」），出货后按控制器给的金额完成，结果页显示实际扣款和释放的差额；没出货 → 释放（AuthVoid → Reversal）。完成被拒 → 不扣款，记 CANCELLED 并上报。限制见 §20（完成后不可退、Interac 部分完成 7–10 天）。

### 21.3 其余要点
*   **记账**：与 Vend 相同——问卡前先写本地日志（`flex_orders.json`），`FlexRecovery` 重启恢复，`FlexSyncWorker` 上云（含 product_id、acquirer_response）。卖门店的 **FLEX** 商品（v2.55；Cael「合作方机器」，`attributes.slot / quantity / art`）。
*   **远程撤销**（Cael 交易记录「撤销」→ `VOID_PAYMENT`）：Cael 从保存的支付返回里取原交易 OriTransId / Trace / Invoice / RRN 一起下发；终端两边都找不到 OriTransId 就拒绝发送（不让 PAYWizard 弹手动输入框）；预授权完成的订单直接拒绝（§20）。
*   **画面**：Vend 展示模式的宫格，≤3 个商品时一行满高；`attributes.art = "firewood"` 画成会燃烧的柴火（1 / 2 / 3 捆逐次变多，余烬与火焰）；英 / 法；语音三遍。
*   **待机**：与 Wash 完全相同——继承 `BaseAdActivity`，空闲 3 分钟打开 `AdActivity` 播 Cael 广告，交易中 / 技术员面板不播（`isCarWashSessionActive`）。曾做过 Flex 自带待机画面，录成视频（`C:\goldsky\store\aegis-flex\flex_attract_firewood.mp4`）后删除，视频作为广告放进播放列表。
*   **与 Wash 共用 255 时**：Flex 启动时连同版本号上报 `devices.vertical_type = FLEX`（v2.55），`guard_qr_payment_mode` 只查 WASH 终端，不再把它当成旧版 Wash 拦下发布；Wash 再启动时报回 WASH + 它的版本。

### 21.4 演示 / 试点前
*   用 Interac 借记卡测一遍（目前只测过 Mastercard）。
*   向 WizarPOS 确认：Q3mini UPT 户外 -30°C；有没有不刷卡的退款接口（云模式）。
*   在 Cael 品牌名里填合作方名称（Ember 是 Outdoor Vend 的产品名，需对方同意）。

## 22. Cael 公共测试模拟器 (Shared Test Simulator in Cael, 2026-11-05)

Cael → Ops → 测试模拟器（`/ops/testsim`，系统管理员）。**以后所有"机器那一侧"的测试都在这一页操作**，新机器类型就加一种 kind；**付款始终是真的**（Aegis 不做假支付模式），只模拟机器。

*   **终端侧**：控制器地址填 `cael` 即用模拟器（`FlexController.CaelSim`），也可在 Cael 设备页远程设置。终端调 `testsim_status`（每 10 秒，同时登记"在用模拟器"）、`testsim_submit`（发请求）、`testsim_answer_of`（每秒取答复）。
*   **页面**：每台终端的就绪 / 未就绪开关、各货道有货 / 售罄（`testsim_set_sold_out`）；待答复的请求倒计时，点「已出货」/「失败」。PREAUTH 订单要输入实际扣款金额（默认 min($0.10, 预授权)），页面和服务器都拒绝超出预授权的金额（`amount_required`）。
*   **数据库**：`testsim.controllers`（ready、message、sold_out、last_seen）、`testsim.requests`（kind = FLEX_DISPENSE，payload、deadline、answer）；只经 `public.testsim_*` RPC 访问（`docs/migrations/2026-11-05_testsim*.sql`）。超过 deadline 未答复 = FAILED。
*   本地替代：`tools/flex-controller-sim`（浏览器控制台，localhost:8080，手动或 `--auto`），终端与电脑同网段时用。


## 23. GoldSky Arke：线上点餐与外卖平台 (Online Ordering & Delivery Platforms, 2026-11-16 ~ 11-17)

Arke = 店家自己的线上点餐（顾客用店铺链接下单、线上付款），以及把外卖平台的订单接进同一套店内流程。设计：`docs/online_ordering_design.md`（Arke 分期）、`docs/uber_eats_design.md`（Uber Eats）。

### 23.1 组成

| 部分 | 位置 | 说明 |
|---|---|---|
| 顾客页 | `web/ourea-scan`（`?s=<链接名>` 店铺页，`?o=<令牌>` 订单页；`ArkeApp.jsx`、`arke-i18n.js`） | 与桌边点餐共用菜品卡、过敏筛选、Nuvei 付款组件；中 / 英 / 法 / 阿四种语言，阿拉伯语从右到左；关闭浏览器翻译 |
| 数据 | schema `online`：`stores`、`orders`、`payments`、`delivery_zones`、`uber_stores`、`uber_events`、`uber_tokens` | 只经 `public.online_*` / `cmp_online_*` / `cmp_uber_*` RPC 访问；Uber 相关写入只给 service_role |
| 付款 | Edge Functions `arke-pay`、`arke-pay-dmn`、`arke-pay-refund` | Nuvei Simply Connect，与桌边付款同一个门店账户；**只认 Nuvei 服务器端确认** |
| 平台接入 | Edge Functions `ubereats-webhook`、`ubereats-ping`；`_shared/uber.ts` | 签名校验、去重、令牌缓存 |
| 店内 | Ourea / Iris：`feature/retail/arke`（`ArkeOrderRepository`、`ArkeViewModel`、`ArkeScreens`）；Iris 配送页的线上区 | 每 8 秒刷新，新单提示音 + 横幅；厨房单 |
| 管理 | Cael 设备 > 线上点餐（`OnlineOrdering.tsx`） | 链接 / 二维码 / 营业时间、自家配送、Uber 门店关联、订单只读列表 |

### 23.2 订单状态

```
Arke 自取:   AWAITING_PAYMENT ──(Nuvei 确认)──> NEW ─> ACCEPTED ─> READY ─> PICKED_UP
Arke 配送:   ... NEW ─> ACCEPTED ─> READY ─> OUT_FOR_DELIVERY ─> DELIVERED
                                     ^              │ BACK（送不到，次数+1）
                                     └──────────────┘
Arke 拒单:   NEW / ACCEPTED（配送单还有 READY）─> REJECTED ─> 退款（未结算作废 / 已结算退款）
未付款:      AWAITING_PAYMENT ─(30 分钟)─> EXPIRED
Uber Eats:   NEW（Uber 推来）─> ...（第 3 步起经 Uber 接口推进）；Uber 取消 ─> CANCELLED
```

*   `online.orders.channel` 区分 `ARKE` / `UBER_EATS`；`fulfilment` 为 `PICKUP` / `OWN_DELIVERY` / `THIRD_PARTY`（Uber 骑手来取 = THIRD_PARTY，店里流程同自取）。
*   单号：Arke 自取 `A<n>`、配送 `D<n>`（每店每日一个序号，付款后才分配）；Uber 单显示 Uber 的 display_id。

### 23.3 自家配送（第 2 期）

*   配送区按邮编前缀，最长前缀优先；不在任何区 = 不送。价格只由服务器算：菜 + 配送费，各自计税（配送费按 `delivery_tax_bps`）。
*   司机就是 Ourea / Iris 上登录的员工（`out_by`）。已线上付款，上门不收钱，因此不进 `public.delivery_orders`（每条业务线各记各的账）。

### 23.4 Uber Eats 渠道

```
顾客 (Uber Eats App) ─> Uber ─(orders.notification, 签名)─> ubereats-webhook
    ubereats-webhook: 验签 → online_uber_event_in（按 event_id 去重；门店号 → 我们的店）
                     → 用缓存令牌 GET 订单详情 → online_uber_order_in（按 Uber 订单号去重，入库 NEW）
    Ourea: online_store_orders 照常拉到，Uber Eats 标、提示音、厨房单「UBER EATS」
Uber ─(orders.cancel / orders.failure)─> online_uber_order_cancel → CANCELLED
```

*   **钱由 Uber 收**：Uber 单没有 `online.payments` 记录，Arke 不给它退款；Arke 顾客订单页查不到 Uber 单。
*   **门店关联**：`online.uber_stores` 只能由系统管理员在 Cael 填；推来的门店号没关联 = 只记日志、不收单，绝不替没关联的店接单。
*   **不丢单**：Uber 没收到 2xx 会重推（最多 7 次）。取不到订单详情时回 5xx、事件记为 `fetch_failed`，等 Uber 重推再收；其余情况回 200 空 body。每条推送和处理结果都在 `online.uber_events`。
*   **11.5 分钟时限**：Uber 推来新单后，11.5 分钟内必须接单或拒单，否则自动取消。第 2 步期间在 Uber 平板上处理，Ourea 改 Uber 单状态会被拒（`order_on_platform`）；第 3 步由 `ubereats-action` 先调 Uber，Uber 确认了才改我们的状态。
*   **令牌**：client credentials，30 天，存在 `online.uber_tokens`（只给 service_role），剩不到 1 天就换。环境由 `UBER_ENV` 决定（默认 sandbox）。

### 23.5 关键规则

*   付款状态只认支付方服务器的确认（Nuvei 通知 / 查询；Uber 由平台收款），网页和终端不能宣布「已付款」。
*   价格、税、配送费只在服务器算；手机只送商品、规格和邮编。
*   一张单只处理一次：Arke 按 `client_ref`，Uber 按渠道 + 平台订单号，推送按 event_id。
*   店是谁只看登录的终端（`dine_device_org()`）或 Cael 的权限，从不信请求里带的门店。

### 23.6 待办

*   付款后邮件：Edge Function 连 SMTP 超时，改 465 或 HTTP 邮件接口（待店主确认）。
*   Uber Eats：等测试门店 → 真推送验证 → 第 3–5 步。
*   第 3 期 Uber Direct（Arke 配送单叫 Uber 骑手）；第 4 期券和会员。

## 24. Cael 界面框架 (Cael Shell on glass-ui, 2026-11-17)

*   **来源**：店主的 `glass-ui` 2.0.2（`D:\MYAPP\glass-ui-v2`）。`src/glass/tokens.css`、`motion.css` 原样复制，升级时整文件替换；Cael 自己的调整只写在 `cael-glass.css`。
*   **外框**：`GlassShell.tsx` 用 React 重画 `<glass-shell>` 的样子（glass-ui 原件是按 hash 路由的平铺列表，Cael 需要 react-router、分组和按权限显示）。页面清单唯一来源 `useNavGroups.ts`，命令面板（cmdk，Ctrl/Cmd+K）也从这里取。
*   **响应式**：≥1280px 左栏带文字；768–1279px 只显示图标、悬停展开；手机底部玻璃标签栏 +「更多」抽屉。左栏可收成图标，记在 `cael.rail.collapsed`。
*   **内容页**：shadcn 变量映射到 glass 日间配色，Card 是白色圆角卡片，Button 是胶囊。
*   **约束**：只有日间模式（店主）；不要给 `.gl-rail` 设 `position`（会盖掉 Tailwind 的 `fixed`，内容被推下约 1000px）；品牌文字加 `translate="no"`（Chrome 会把 "GoldSky Cael" 翻成中文）。

## 25. Aegis QR：手机扫码付款、无刷卡终端 (Aegis QR — Phone Pay without a Card Terminal, 2026-12-07)

名称 Aegis QR（店主 2026-12-07 定），硬件称"扫码盒"，技术标识 `qrbox`。对标 WeVend PayQR：机器里装一块便宜的控制板，机器上贴一张固定二维码，顾客用手机付款，控制板发脉冲启动机器。设计草案与待定事项：`docs/qr_box_design.md`。**状态：第 1 期（云端、网页、模拟器、Cael）已做并在沙箱测过（v2.71）；第 2 期 EdgeNexus 固件已写、编译通过，待上板测试（§25.8）。**

### 25.1 定位与范围
*   **低价入门**：给不买刷卡终端的小运营商，或给已有投币机加一种付款方式。
*   **付款方式**：Nuvei 线上收款（Simply Connect）：信用卡、Visa/Mastercard 借记卡、Apple Pay、Google Pay。**不支持 Interac 借记卡**，所以替代不了刷卡终端。
*   **机器**：先做脉冲启动（洗车位、吸尘、充气、洗衣机投币口、按摩椅、摇摇车）；MDB 售货机放第 4 期。
*   **与现有 Aegis 终端的"手机付"不是一回事**：终端付款页显示二维码那条路（`create-qr-session`，`platform_settings.qr_payment_live = false`，`docs/migrations/2026-10-06_qr_payment_guard.sql`）仍未上线，另行处理。

### 25.2 组成
| 部分 | 内容 |
|---|---|
| 扫码盒 | **GoldSky EdgeNexus**（§18，`gs-EdgeNexus`）：ESP32-S3（ESP-IDF / FreeRTOS），3 路继电器，2 路光耦隔离输入（可接"机器在运行"），0.96" OLED，按键，看门狗；12 V 供电。目前只有 Wi-Fi，4G 版待加（北美认证的 LTE Cat-1，型号待定）。外壳 IP54–65、户外低温要验证。固件加 Aegis QR 模式（§25.8）；本地不存付款数据 |
| 顾客页面 | `web/ourea-scan` 入口 `?q=<qr_token>`（`QrApp.jsx`、`qr-i18n.js`）：机器名 + 大套餐按钮（Aegis 风格，大字粗体），离线 / 忙时不让付，Simply Connect 付款（目前只开信用卡，Apple Pay / Google Pay 待在 Nuvei 开通），启动后倒计时；zh/en/fr/ar。Nuvei 表单在同一页面不能二次挂载，所以"再买一次 / 换一个"刷新页面 |
| Edge Functions | `qrbox-pay`（不登录，`qr_token` 当凭证：`info` / `open` / `confirm` / `cancel`）；`qrbox-pay-dmn`（Nuvei 通知，验签）；`qrbox-link`（扫码盒：`hello` / `poll` / `ack`，HMAC）；`qrbox-sweep`（定时：超时撤销、离线告警） |
| 数据 | schema `qrbox`，只经 `public.qrbox_*` / `cmp_qrbox_*` RPC：`qrbox.boxes`（`device_sn`、`qr_token`、`link_key`、脉冲设置、可卖套餐、固件版本、`last_seen`）、`qrbox.payments`（状态机 + Nuvei `session_token` / `order_id` / `transaction_id` + 撤销记录；启动命令就是付款单本身，不另设命令表；同一台机器同时只能有一笔 PAID/SENT，唯一索引保证）。盒子同时登记在 `public.devices`（`vertical_type = 'QRBOX'`，新列记得 GRANT SELECT）；套餐用 `public.products`（`vertical_type = 'QRBOX'`，`attributes.pulses / minutes / output`） |
| Cael | 设备列表新类型 Aegis QR（在线、固件、最后心跳）；每台脉冲设置与打印二维码；套餐沿用产品编辑；交易进交易监控与日报；测试模拟器新增"扫码盒"一类（§22） |
| 收款账户 | 门店自己的 `merchant_acquirer_accounts`（与 Scan / Arke 相同） |

复用：`_shared/nuvei-checkout.ts`（`openOrder` / `getPaymentStatus` / `verifyDmn` / `voidOrRefund`）、`scan-pay` / `scan-pay-dmn` / `arke-sweep` 的结构、Wash 的脉冲参数、`tools/flex-controller-sim` 的写法（新写 `tools/qrbox-sim`）、Wash VIP / 优惠券（第 3 期余额）。

### 25.3 一笔付款
```
顾客手机 ─扫码─> ourea-scan ?q= ─open/confirm─> qrbox-pay ─> Nuvei
                                         qrbox-pay-dmn <─DMN─┘
                                               │ PAID → 写启动命令
扫码盒 ─poll(每 3 秒)─> qrbox-link ─带回命令─> 发脉冲 ─ack─> STARTED
qrbox-sweep：PAID/SENT 20 秒内无 ack → Nuvei 撤销 → VOIDED
```
| 状态 | 条件 |
|---|---|
| OPEN | 选了套餐，Nuvei 开好单 |
| PAID | Nuvei 服务器端确认（DMN 或 `getPaymentStatus`），手机的话不算 |
| SENT | 启动命令已交给扫码盒（随某次 poll 带回） |
| STARTED | 扫码盒回报脉冲已发出，钱才算收下 |
| VOIDED | PAID / SENT 后 20 秒无回报；结算前 void，结算后 refund（`voidOrRefund`）；撤销也失败 → CRITICAL，人工退款 |
| FAILED / CANCELLED | 付款失败 / 顾客关掉付款页 |

### 25.4 规则
*   **不启动就不收钱**（与 §19.3、§21.2 同一原则）；付款只认 Nuvei 服务器端确认。
*   **付款前检查**：`last_seen` 超过 60 秒 → 页面显示"机器离线"，不能付；同一台机器已有 PAID / SENT 未结束 → 不开第二笔（与 Wash 防重复付款同一思路）。
*   **回报去重**：`ack` 按 `payment_id` 幂等，盒子可重发；同一命令只执行一次（盒子记最后执行的命令号，断电后由服务器状态兜底）。
*   **身份**：Cael 登记时生成每台密钥（系统管理员可看，写进固件）；请求和应答都用 HMAC-SHA256 签名（`${ts}.${body}`，头 `X-Qrbox-Ts` / `X-Qrbox-Sig`），时间差超过 2 分钟拒绝。HMAC 校验需要服务器拿到原密钥，所以库里存的是密钥本身，放在只有 service_role 能读的表里（同 `merchant_acquirer_accounts.shared_secret`），不是哈希。二维码泄露无妨（付款前还有在线 / 进行中检查）。
*   **Nuvei 服务器通知（DMN）在沙箱从没到过**（扫码点餐和 Aegis QR 的付款都是手机页面查到的）：顾客付完就关页面，付款会停在 OPEN。`qrbox-sweep` 对 6 分钟还没结果的付款问 Nuvei 一次（`sweep_checked_at`）：已扣款 → 记下，已过 5 分钟启动窗口 → 自动撤销；否则 → 未付款。
*   **邮箱**：Nuvei 要求，沿用 Scan：只转给 Nuvei，不存。
*   **测试**：真实付款一律 $0.10；不在 253 / 254 现场机器上测。

### 25.5 通信选择
*   **HTTPS 轮询 `qrbox-link`**，不让盒子直连 Supabase：ESP32 跑 Realtime 的 Phoenix 协议太重，MQTT 又要多一个服务。
*   代价：每台每天约 2.9 万次调用。台数多了改为空闲 10 秒、有顾客打开付款页时加快到 2–3 秒；再多则换 MQTT。

### 25.6 分期
1.  **云端 + 网页 + 模拟器**（不用硬件）：迁移、四个函数、顾客页面、Cael 设置、`tools/qrbox-sim`；Nuvei 沙箱，再 $0.10 真付；含"不回报 → 自动撤销"。
2.  **样机**：EdgeNexus 板 + Aegis QR 模式固件（§25.8），桌上接 LED，再接一台测试机器；测断网、断电、重复回报、过期命令不执行。
3.  **充值余额**：一次充 $10 / $20，之后扫码直接扣，避开小额线上手续费；复用 Wash VIP / 优惠券。
4.  **MDB**：售货机用的 MDB 无现金外设版本。

### 25.7 待老板定
手上有几块 EdgeNexus 实物、什么时候要 4G 版；Nuvei 线上收款每笔固定费（决定 $2 小单是否划算、第 3 期是否提前）；第一个试点；卖法（卖断 / 低价或免费给 + 月费 / 按交易抽成）。

### 25.8 EdgeNexus 固件要改的地方（Aegis QR 模式）
EdgeNexus 现有：每 2–5 秒轮询 `device_commands`（直连 Supabase REST）→ 按 `payload` 的 `bay_id / pulses / duration_sec` 驱动继电器 → 服务**做完**才回报 COMPLETED / FAILED；断网缓存补传（`offline_cache`）；远程重启；OLED 显示脉冲进度；HMAC 校验代码（`security/hmac_verify`，未启用）；MQTT 通道（`transport_mqtt`，未启用）；PAX IM30 串口 / USB 协议（`components/pax`）。

| 改动 | 原因 |
|---|---|
| 云端改走 `qrbox-link`（`hello` / `poll` / `ack`），不再直连 `device_commands` 和 Supabase 密钥 | 盒子不持有数据库凭证；命令和付款单在 `qrbox` schema |
| 启用 HMAC：请求带 SN + 时间戳签名，命令也由服务器签名、盒子验 | 现有代码已写好，只是没打开 |
| 脉冲**发出后立刻** `ack`（STARTED），服务结束另报一次（可选） | 现在要等整个服务结束才回报，可能几分钟，会被 20 秒超时误撤销 |
| 命令带截止时间（如下发后 15 秒），过期不执行，回 EXPIRED | 防止断网恢复后很晚才启动、而钱已被撤销 |
| Aegis QR 模式下启动命令**不进**断网补传队列；`ack` 可重发、按 `payment_id` 去重 | 补传只用于回报，不能补执行 |
| 关闭 PAX 部分 | Aegis QR 没有刷卡终端 |
| 4G 版（Cat-1 模块，PPP） | 户外很多地方没有 Wi-Fi |
| OLED 显示二维码对应的机器名、在线状态、"已付款，启动中" | 现场排障；顾客看得到在启动 |

**一个盒子带三台机器（2026-12-07，迁移 `2026-12-07_aegis_qr_machines.sql`，已应用）**：参考 StreamPay 洗衣店广告。EdgeNexus 3 个输出各接一台机器，表 `qrbox.machines`（每个输出一行：自己的二维码令牌、名称、型号说明、照片、脉冲宽度 / 间隔、可卖套餐、启用）；原来每个盒子的二维码搬到它的输出 1，旧贴纸照常能用。"同时只能启动一次"改为按机器算，同一盒子的两台机器可以同时启动；输出口由机器决定（套餐不再设输出）。照片在 Cael 上传到 `ad-media/<org>/qr-machines/`，只接受这个存储桶的地址。顾客页显示照片和型号说明。盒子通信协议不变（命令本来就带 output / pulse_ms / gap_ms）。验证：状态检查 28 项、Cael RPC 8 项全过；沙箱真付款 $3 扫第二台机器的码 → 模拟盒子输出 2、12 个脉冲 × 300 ms → 已启动。

**第 2 期已写（2026-12-07，gs-EdgeNexus 5e36325，固件 v1.1.0）**：组件 `firmware/components/qrbox`，NVS 模式 `qrbox` / `wash`（默认 wash，洗车路径不变）。已做：`qrbox-link` 签名轮询与回报（双向 HMAC，无服务器签名的应答不理；时钟用 SNTP，再用服务器应答时间校准，第一次 401 用 `Date` 头）、脉冲一开始就回 STARTED（送不出去重发 60 秒）、过期回 EXPIRED、上一位顾客的脉冲没发完就等、但不超过截止时间；发脉冲前把命令号写入 NVS，断电重启不会再启动一次、只补 STARTED；不跑 PAX / `device_commands` / 断网补传；Wi-Fi 每 30 秒重连；OLED 显示 SN / 在线 / 脉冲进度；串口设置命令（`wifi` / `sn` / `qrkey` / `mode` / `status` / `reboot`）；`relay_activate_pulses` 按每台盒子的脉冲宽度 / 间隔。ESP-IDF 5.3 编译无警告；**还没在板子上跑过**，台架测试清单在 gs-EdgeNexus `docs/GS-EN-DevManual.md` §6。未做：4G 版、机器运行信号（光耦输入）回报。
