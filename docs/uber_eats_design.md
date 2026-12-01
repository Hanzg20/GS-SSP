# Uber Eats 订单接入 Ourea 设计草案

2026-11-17 草案。老板定的方向：先做 Uber Eats 外卖平台对接（顾客在 Uber Eats App 下单，订单进店里的 Ourea）；Uber Direct（Arke 配送单叫 Uber 骑手）以后再做。

## 和 Uber 的约定（官方文档，2026-11-17 查）

- 文档：Marketplace APIs <https://developer.uber.com/docs/eats/introduction>，订单接入 <https://developer.uber.com/docs/eats/guides/order-integration>，Webhook <https://developer.uber.com/docs/eats/guides/webhooks>，沙盒 <https://developer.uber.com/docs/eats/guides/sandbox>。
- 鉴权：OAuth 2.0 client credentials，`POST /oauth/v2/token`（client_id、client_secret、grant_type=client_credentials、scope）。令牌 30 天有效，缓存起来用。
  - 沙盒：令牌域名 `https://sandbox-login.uber.com`，接口域名 `https://test-api.uber.com`。正式：`https://auth.uber.com`、`https://api.uber.com`。**令牌和接口的域名必须同属沙盒或同属正式**，混用会鉴权失败。
- 新订单：Uber 推 `orders.notification` Webhook（`resource_id` = 订单号，`user_id` = Uber 的门店号，`resource_href` = 取订单详情的地址）。必须马上回 200、空 body；然后 **11.5 分钟内**调接单（accept_pos_order）或拒单（deny_pos_order），否则 Uber 自动取消。门店开了电话提醒的话，90 秒没处理 Uber 会打电话。
- Webhook 签名：请求头 `X-Uber-Signature` = 用 client secret 对原始 body 做 HMAC-SHA256，小写十六进制。验不过就不收。
- 重试：我们回 5xx 或超时，Uber 在 10 秒、30 秒、60 秒、120 秒……后重试，最多 7 次。所以同一个订单可能来好几次，入库必须按 Uber 订单号去重。
- 其他事件：`orders.cancel` / `orders.failure`（订单取消）、`orders.release`、`orders.scheduled.notification`（预约单）、`store.status.changed` 等。
- 已知不确定：文档里接口路径有两套写法（`/v1/eats/orders/{id}/accept_pos_order` 和 `/v1/delivery/orders/{id}/accept_pos_order`），出餐（mark ready）的路径也不一致。**拿到沙盒令牌后先逐个试通，再写死。**
- 上线：沙盒权限不等于正式权限。正式要另建 PRODUCTION 应用，通过 Uber 的集成验收（Production Validation）。

## 我们这边的做法

- **订单存哪**：放进 `online.orders`，加一列 `channel`（`ARKE` / `UBER_EATS`）和 Uber 的订单号（同一渠道内唯一）。这样 Ourea 现有的"线上订单"界面、提示音、横幅、厨房单直接能用，不用另做一套。
  - Uber Eats 的钱是 Uber 收的，**我们不记付款**：`online.payments` 里没有它的记录，Arke 的退款流程也不碰它。拒单走 Uber 的 deny 接口。
  - 订单号显示 Uber 的取餐码（display_id），厨房单印"UBER EATS"。
- **门店对应**：新表记"我们的门店 ↔ Uber 门店号"，在 Cael 里由系统管理员填。Webhook 来了按 Uber 门店号找到门店；找不到就记日志、不入库（也不替店家接单）。
- **Webhook**：新 Edge Function `ubereats-webhook`（verify_jwt 关闭，靠签名）：验签 → 按订单号去重 → 回 200 → 取订单详情 → 入库为 NEW。取消事件把订单改成"已取消"并告诉 Ourea。
- **店里操作**：Ourea 点"接单 / 做不了 / 做好了"时，Uber 渠道的单先由服务器调 Uber 的接口（新 Edge Function `ubereats-action`，按设备鉴权，和 `arke-pay-refund` 一样），Uber 确认了再改我们的状态。Uber 没确认就告诉店员，不假装成功。
- **菜单**：第一步不同步菜单，订单里的菜按 Uber 给的名字和选项打厨房单。第二步再做"把 Cael 的菜单推到 Uber"和"售罄同步"。
- **令牌**：服务器缓存，30 天内复用，快过期时换新；只有 Edge Function 能读。

## 分步

1. 连通：密钥存进 Supabase，`ubereats-ping` 拿到沙盒令牌。**2026-11-17 通过**：`eats.order eats.store` 都给了，30 天有效。`GET /v1/eats/stores` 和 `/v1/delivery/stores` 都回 200（`/v2/eats/stores` 404），但门店列表是空的，要等 Uber 给测试门店。`ubereats-ping` 带 `probe` 可以试只读 GET。
2. 收单：门店对应表、Webhook 入库、Ourea 上能看到 Uber 单（先只看不操作）。**2026-11-17 已做、已上线**：迁移 `2026-11-17_uber_eats_orders.sql`（已应用），`ubereats-webhook`（已部署；未签名 / 签名错 401）。模拟单在 Scan E2E 店走通：未关联门店不收、入库为 NEW、重发和同单不同事件只收一次、单号和事件对不上拒收、取不到详情留待 Uber 重试、Ourea 看得到但改不了（`order_on_platform`）、Arke 顾客页查不到 Uber 单、取消改成 CANCELLED。还差：Uber 真推送（等测试门店）。
3. 操作：接单 / 拒单 / 出餐调 Uber 接口；取消事件同步。
   **2026-11-20 已做、已部署，等真单验证**：Uber 已把三家测试店接到我们的 app（`pos_data.integration_enabled = true`，`order_manager_client_id` 是我们，菜单 24 小时开放），不用再调激活接口。`ubereats-action`（终端鉴权）：接单 → `accept_pos_order`；新单拒单 → `deny_pos_order`（Ourea 的拒单理由对应 ITEM_AVAILABILITY / CAPACITY / STORE_CLOSED / OTHER）；已接的单再拒 → `cancel`（OUT_OF_ITEMS / RESTAURANT_TOO_BUSY / KITCHEN_CLOSED / OTHER）；出餐、取走、配送只记我们这边。Uber 说可以才改我们的状态（`online_uber_step_apply`，迁移 `2026-11-20_uber_eats_actions.sql`）；`/v1/eats/orders` 404 时再试 `/v1/delivery/orders`。Ourea 上 Uber 单和 Arke 单同样的按钮，拒单不走我们的退款。测试单：用开发者账号在 Uber Eats 下单到测试店地址。
   **2026-11-27 真单验证**：收单和接单在沙盒真单上走通（Test3 Cafe 39F42：webhook 入库 NEW → Ourea 接单 → Uber 那边 ACCEPTED）。踩过的坑：Uber 签 webhook 用的是 Dashboard Webhooks 页的 **Signing Key**（存成 `UBER_WEBHOOK_SECRET`），不是 client secret；签名在 `X-Uber-Signature-New`（两个头都验）。推送里的 `resource_href` 即使是沙盒也写 `api.uber.com/v2/eats/order/<id>`，要换成我们自己的接口域名再取；沙盒 `/v2/eats/order` 和 `/v1/delivery/order` 200，`/v1/eats/order` 404。每次调用（含被拒的）记在 `online.uber_webhook_hits`（30 天，迁移 `2026-11-27_uber_webhook_hits.sql`），因为函数日志只留 24 小时。拒单也验证了（BD2C6）：`deny_pos_order` 回 204，我们记 REJECTED；但 Uber 那边订单仍是 OFFERED，到下单后 11.5 分钟才变 FAILED（文档："does not necessarily cancel the order immediately"——门店若允许在 Uber 平板上接被拒的单就会这样；拒单即取消是 Uber 那边的门店设置）。这期间没有收到 `orders.cancel` / `orders.failure` 推送。还差：接单后取消、顾客在 Uber 取消。
4. 菜单和售罄同步。
   **2026-11-28 已做、已上线，沙盒验证通过**（迁移 `2026-11-28_uber_eats_menu.sql`，Edge Function `ubereats-menu`，`_shared/uber-menu.ts`）：
   - 每个 Uber 门店单独开关"菜单用 Cael 的"（`online.uber_stores.menu_sync`，Cael → 线上点单 → Uber Eats，系统管理员；默认关）。因为 Uber 的上传会**整份替换**菜单，打开时先确认。
   - 推上去的就是 Arke 卖的：门店在售、没有"线上隐藏"的 RETAIL 商品，按 `attributes.category` 分类（没分类 = "Menu"），带选项（`modifier_groups`，每个选项在 Uber 是一个 item）、照片（只要 https）、描述、税率（`tax_rate`，价外税）；价格 = Cael 价 + 门店的 Uber 加价（`price_markup_bps`）；营业时间 = Arke 的线上营业时间，没设就全天。`stock_qty <= 0` 的菜上去就是售罄（suspend 一年）。菜的 `external_data` 是我们的商品 id，Uber 来单时订单行带回 `product_id`（`online_uber_order_in` 只认本店的商品）。
   - 什么时候推：改菜（名字、价格、选项、分类、上下架、线上隐藏）或改营业时间 → 门店菜单标"待推"，最后一次改动 1 分钟后整份上传（连着改只推一次）。只是卖完 / 补货（`stock_qty` 跨过 0，卖单、Ourea 库存、Cael 都算）→ 单个菜品更新（`POST .../menus/items/{id}`，suspend / 取消 suspend）。pg_cron 每分钟 `online.uber_menu_kick`，有事才叫 `ubereats-menu`；失败按 1、2、3…最多 30 分钟间隔重试，结果显示在 Cael。从没整份上传过的门店不发单品更新（Uber 会 404）；单品 404 就改成整份重推。空菜单、一周都不营业的菜单不推（不会把 Uber 菜单清空）。
   - 沙盒实测（Test3 Cafe，Scan E2E 的 8 道菜）：`PUT /v2/eats/stores/{id}/menus` 204，读回 4 个分类、15 个 item（8 道菜 + 7 个选项）、2 个选项组、售罄的小笼包是 suspended；拍黄瓜改库存 0 → Uber 上 suspended，改回 → 取消 suspend（`suspend_until: null` 有效）；库存从空改成 5（没跨 0）不触发推送；改描述 → 1 分钟后 cron 自动整份重推。
   - 还没做：按 Uber 菜单类型（外送 / 自取）分开定价。
5. 正式验收。Uber 的顺序（going-live 文档）：约联合端到端测试 → Uber 放行后，用单独的正式 Uber 账号建 PRODUCTION 应用 → 把 client_id 发给 Uber 给权限开白名单 → 勾选权限、填 Webhook、存密钥（`UBER_ENV=production`）→ 试点门店（提前一周告诉合作经理，连续 3 天成功率 98% 以上）→ 更多门店。NDA 和 API 许可协议已签（老板 2026-11-28）。验收清单里缺的先补：
   - **5a 暂停 / 恢复、备餐时间、过敏原、餐具（2026-11-28 已做、已部署）**（迁移 `2026-11-28_uber_eats_store_status.sql`，Edge Function `ubereats-store`）：
     - 暂停 / 恢复：Ourea 线上订单右上角显示 Uber 现在的状态（每次都问 Uber，问不到就显示"状态未知"），点开可暂停 30 / 60 / 120 分钟或恢复，店里关联的所有 Uber 门店一起改；全部被 Uber 接受才算成功，谁点的记在 `online.uber_status_log`。路径是 `/v1/eats/store/{id}/status`（`stores` 那个 404）。改状态要 `eats.store.status.write`，单独申请、单独缓存令牌（`uber_tokens.env = 'sandbox:status'`），没有这个权限也不影响收单。**沙盒应用本来就有这个权限**（以前没申请而已）。模拟器 Ourea 实测：三家测试店暂停 → 读回 Paused，恢复 → 读回 Open。到点自动恢复也测过（2026-11-29）：暂停 30 分钟到 14:31:36，14:30 查还是 `OFFLINE` + `PAUSED_BY_RESTAURANT` + `paused_until`，14:32 起三家都是 `ONLINE`，没有人点恢复，Ourea 按钮自己变回 Open。当时 "paused until" 提示还留在页面上，已改成所有店恢复后自动收起（实测：从 Ourea 外恢复后提示消失）。
     - 备餐时间：在读过的 Uber 文档里没找到改门店备餐时间的接口（门店详情只能读 `avg_prep_time`）；接单时把店员选的分钟数作为 `pickup_time`（Unix 秒）传过去，Uber 回 400 就不带它再接一次。**等真单验证。**
     - 过敏原：`special_requests` / `customer_request` 下任何 `allerg*` 字段都写成 `ALLERGY: …`，放在菜品 / 整单备注最前面（订单卡片红字，厨房单照印），读不懂的也提示去看 Uber，不会丢；备注上限放宽（菜品 1000、整单 1500）。要餐具（`packaging.disposable_items.should_include`）写成 "Include cutlery"。字段位置来自文档摘要，只有单元测试，**等带过敏的测试单验证**（POS 门店默认关闭过敏备注，要 Uber 开）。
   - **5b 商家授权接入（2026-11-29 已做、已上线，只对系统管理员开放；真授权还没测）**（迁移 `2026-11-29_uber_eats_connect.sql`，Edge Function `ubereats-connect`，`_shared/uber-connect.ts`，Cael 线上点单 → Uber Eats 和 `/uber/callback`）：
     - 流程：Cael 点"用 Uber 账号授权接入" → 商家在 Uber 登录授权（`eats.pos_provisioning`）→ 回到 `https://cael.si-sky.com/uber/callback` → 服务器换商家令牌、读门店列表 → 选门店（默认都不勾）→ 先关联再 `POST pos_data`（`is_order_manager: true`、`integrator_store_id` = 我们的门店 id）→ 用我们自己的令牌读 `pos_data`，Uber 说是才算接入。Uber 明确拒绝（4xx）就撤掉这次新建的关联；超时 / 5xx 先留着等确认（CONNECTING）。
     - 安全：`state` 一次性、15 分钟、只存哈希，只有发起的 Cael 用户能继续（防止把自己的授权链接发给别的商家，把人家的店接到自己名下）；每一步都重新查权限（`catalog.manage`）；只能接入 Uber 列给这个商家的门店；商家令牌只在服务器（`online.uber_connects`），最多 30 分钟，完成或取消就删，pg_cron 每 5 分钟清理，不到浏览器。门店由别的系统接单时，要单独确认替换。接入 / 断开记在 `audit_logs`。
     - 状态（`uber_stores.integration`）：CONNECTING 等确认 / PENDING 要先推菜单 / ACTIVE 我们接单 / NOT_MANAGER 别的系统接单 / OFF 未接入，空 = 手动关联、还没查过。只按读到的 `pos_data` 改。`store.provisioned` / `store.deprovisioned` 的内容没有公开文档，webhook 只从里面找我们认识的门店号，再去问 Uber。OFF / CONNECTING 的门店不推菜单，也不出现在 Ourea 的暂停按钮里。
     - 断开：`PATCH pos_data {integration_enabled: false}`（可以再授权接回来）；还有没处理完的 Uber 单就不让断。还接入着的门店不能直接"取消关联"（否则 Uber 照样派单，没人看见）。
     - Cael 在 Supabase 登录组件之前先取走并清掉回调参数（`src/lib/uberReturn.ts`）：它会把 Uber 的 `error_description` 当成自己的登录错误。
     - 开放给商家：Uber 开通权限、真授权测过以后，把 `platform_settings` 的 `uber_connect_live` 设成 `true`。地址可用 `UBER_REDIRECT_URI`、`UBER_AUTHORIZE_URL` 改（Uber 文档里授权域名有 auth.uber.com 和 login.uber.com 两种写法，沙盒没写；`sandbox-login.uber.com/oauth/v2/authorize` 实测会跳到 Uber 登录页）。
     - 已测：数据库规则（回滚事务里）、未登录 / 只带公开密钥 401、线上回调页的"取消授权"和假授权码、刷新状态（三家测试店都是 ACTIVE）、授权按钮能打开 Uber 登录页。**没测：登录授权、回调地址和权限 Uber 认不认、换令牌、门店列表、激活、断开、真的 store.* 通知。**
     - 2026-11-29 读三家测试店的 `pos_data`：`allowed_customer_requests.allow_single_use_items_requests = false`（顾客可能选不了餐具）、`webhooks_config.schedule_order_webhooks.is_enabled = false`（预约单通知没开）。这几个字段公开文档没写，要问 Uber 怎么开。
   - **统一测试（2026-11-29 晚，沙盒真单，平板 TB375FC）：**
     - 8F64C（Test2，商家配送）：2 秒入单，接单选 30 分钟，接单后从 Ourea 取消，Uber 变成 CANCELED。
     - 46305（Test1，Uber 配送）：接单选 15 分钟。接单后顾客没有取消入口，我们直接调 Uber 取消接口（等于店家取消）：约 1 秒收到 `orders.cancel`，自动改成 CANCELLED。通知里没写是谁取消、为什么取消。
     - 92694（Test3，自取，7 种 8 份，带选项）：菜品、选项、金额、税都和 Uber 一致；接单选 10 分钟；Ready → Picked up 正常（那时 Uber 已经是 FINISHED）。
     - `pickup_time` 三单都生效（Uber 的 `estimated_ready_for_pickup_at` 和我们的 `ready_by` 差 2 秒），可以往后也可以往前调。没看服务器日志，按时间推断没有走"去掉时间再试"。
     - 92694 超时约 65 分钟时 Uber 还是 ACCEPTED；00:21 到 00:38 之间变成 FINISHED，**没有任何通知**。我们没有通知过 Uber 完成，原因没确认。
     - Ourea 开着时新订单会响。后台没测。
     - **没测成：** 顾客自己取消（这个账号没有入口，超时后也没有）、餐具和备注（下单页没有）、过敏、预约单、退款是否到账。
   - **测试后的修复（2026-11-30，迁移 `2026-11-30_uber_eats_live_fixes.sql`；服务器已上线，Ourea 已编译、单元测试通过，还没装到平板上测）：**
     1. 后台提醒：查单和响铃从界面移到 `ArkeWatch`（Compose 在后台不更新，PIN 锁屏时也没有提示音），`ArkeAlertService`（前台服务，specialUse，保持 CPU 唤醒）让它在后台继续运行，只给有线上订单的店开（`online_store_takes_orders`）。看不到 Ourea 时另发系统通知，点开进线上订单，付款中不跳走。Uber 新单按收到后 11 分钟算，最后 5 分钟响警报（只在终端算，不改 `online.accept_by`）。启动时还没接的订单也会响。强行停止应用后收不到。
     2. 取消提醒：接过的订单被平台取消，所有终端每 8 秒响一次，顶部红条"停止制作"，点"知道了"才停（`cancel_seen_at`，最多 12 小时）。我们自己拒单时，如果 Uber 的取消通知先到，仍然记成店家拒单。
     3. 商家配送（`DELIVERY_BY_RESTAURANT`）：`eater.delivery` 存进 `delivery_address`，订单卡和厨房小票显示地址 / 建筑名、单元、送达方式、备注。Uber 常常只给 Google 地点编号，所以卡片上有地图按钮和二维码。只对新订单有效。配送状态接口（`eats.store.orders.restaurantdelivery.status`，started / arriving / delivered）还没接，要先申请权限。**平板上测过之前，不要给商家配送的店开通。**
     4. 定时核对：`ubereats-orders` 由 pg_cron `uber-orders` 叫醒，没处理完的 Uber 单每 5 分钟（没接的每 2 分钟，最多 3 天）问一次 Uber。Uber 取消 / 拒绝 → CANCELLED；Uber 完成 → `external_done_at`，订单卡提示，由店员点"结束订单"，不自动改成已取餐；其他情况和读不到都不改。
     - 89a1b78 已在 2026-11-30 01:20 装到平板：后台服务在跑、通知权限已开、在桌面时约 9 秒查一次单。**响铃、通知、锁屏、取消提醒、地图还没用真单测（老板让测试先放下）。**
   - **商家自己配送的流程和状态（2026-11-30，迁移 `2026-11-30_uber_eats_delivery_status.sql`；服务器和 Cael 已上线，Ourea 已编译、没装到平板；真单没测）：**
     - 新的 `DELIVERY_BY_RESTAURANT` 订单改成 `OWN_DELIVERY`（以前是 THIRD_PARTY），在线上订单和配送页走"出发 → 已送达 / 带回"。Uber 没给地址也照收，卡片提示去 Uber 看。接单选的分钟数仍然是"做好"时间，不是"送到"时间。
     - 出发 → `started`，送达 → `delivered`（`POST /v1/eats/orders/{id}/restaurantdelivery/status`，权限 `eats.store.orders.restaurantdelivery.status`，单独申请和缓存令牌 `:delivery`）。`arriving` 不发（没有对应的操作，文档不要求每种都发）。带回再出发不重复发 started。
     - **先改我们的，再告诉 Uber**（和接单 / 拒单相反）：送餐员已经出发，不能因为 Uber 没答应就卡住。`ubereats-action` 马上发，没成功的由 `ubereats-orders` 重试（1、2、3…最多 30 分钟一次，6 小时内）；除 401 / 403 / 408 / 429 以外的 4xx 算明确拒绝，不再发。没告诉成功时卡片、配送页和"今天已完成"显示"Uber 还没更新，请到 Uber Eats 更新"。沙盒应用有这个权限（2026-11-30 真单验证）。
     - 配送中的订单也会和 Uber 核对，也能被 Uber 取消（提示"在配送途中被取消，请联系送餐员"）。Uber 已完成的配送单点"结束订单"记为已送达。
   - **预约单（2026-11-30，只有安全提醒）：** `orders.scheduled.notification` 来的单，备注最后加 "SCHEDULED: check the time on Uber Eats"（过敏仍在最前），接单时不传 `pickup_time`。读过的公开文档没写哪个字段是预约时间，也没写两种通知会不会都发、接单期限怎么算；测试店没开预约单通知。Ourea 仍按收到后 11 分钟倒计时。完整功能等 Uber 回复。
   - **第二轮真单测试（2026-11-30 上午，平板 TB375FC，08:07 装了 e1fd4b3）：**
     - 62B7D（Test3 门店；Uber 给的类型是 `DELIVERY_BY_UBER`，店名里的 "pickup only" 不代表每单都是自取；7 种 8 份，商品全部对上）：08:16:13 入单时 Ourea 在前台，有横幅；息屏后 08:17:05 看到新订单通知，08:22:22（约 6 分钟）看到通知变成紧急；亮屏后 08:22:52 已在线上订单页；08:23:12 接单，选 15 分钟，接单后没再看到通知。
     - 老板确认：到单时响一声；闹钟是息屏时开始响的，约每 8 秒一次，接单后停；点通知直接进线上订单页。系统播放记录：闹钟 08:22:20 开始（约 6 分钟，不是 8 分钟），大多约每 8 秒一次，最后一次 08:23:10，08:23:12 接单。
     - 取消提醒（老板同意后，沙盒 API 只取消这一单一次，等于店家取消；取消前 Uber 是 ACCEPTED）：08:28:42.5 发出，Uber 回 200，08:28:43.7 收到 `orders.cancel`，自动改成 CANCELLED，Uber 读回 CANCELED。平板停在桌面，08:28:46 看到取消通知；08:29:55 店员在 Ourea 确认（记了是谁）。老板确认：桌面弹出通知、闹钟响、点通知直接进线上订单页、确认后停。没查退款；不代表顾客取消。
     - 8378A（Test2，`DELIVERY_BY_RESTAURANT` → `OWN_DELIVERY`；Uber 只给了 Google 地点编号、送达方式和备注，`business_name` 是空的）：08:39:01 入单（前一次查到的前台应用是 Chrome，不是 PIN 页），08:39:10 在桌面看到通知；08:42:24 接单，Ready by 08:57（15 分钟后）；08:45:37 做好。
     - **配送状态两种都被 Uber 接受，都是第 1 次就成功：** 08:46:19 出发 → `started`（Uber 的 `estimated_ready_for_pickup_at` 变成 08:46:19，状态仍是 ACCEPTED，`deliveries` 是 null）；08:49:24 送达 → `delivered`，约 15 秒后查 Uber 已是 FINISHED，没有收到别的通知。**沙盒应用有 `eats.store.orders.restaurantdelivery.status` 权限**（令牌 30 天）；正式应用要另外申请。
     - 测出两个显示问题，已改（8c30521，08:53:59 装到平板，79996 上看过都正常）：① 有配送单时页面变 4 栏，卡片名字旁的 Uber Eats 标签被挤成黑色竖条 → 标签放不下就换行；② Uber 把"大堂见面"写成备注代码 ` MEET_IN_LOBBY`（前面有空格），送达方式仍是 `DELIVER_TO_DOOR`，两个互相矛盾 → 显示和小票改成"在大堂见面交接"，代码不再当备注显示；其他没见过的代码原样保留。
     - 79996（Test2，平板停在 PIN 页）：09:09:41 入单，PIN 页上弹出通知；**老板没听到声音**。系统播放记录：09:09:50 喇叭放了通知音，不到 0.3 秒就停（通知音量 8/15，没静音）——`TONE_PROP_PROMPT` 本来就只有这么长，又只响一次。09:12:54 接单（10 分钟）；09:14:53 出发 → `started`；带回（No one home，次数 1，不通知 Uber）；09:16:42 再出发，**没有重复发 `started`**；09:17:47 送达 → `delivered` 第 1 次成功，Uber 变成 FINISHED。卡片标签、Meet in the lobby、Tried 1× 都显示正常。
     - 已改（44fd097，`OrderAlertTest` 11 项通过，10:20:10 装到平板）：① 新订单连响 4 声，没接单时约每 30 秒再响一次，最后 5 分钟还是约 8 秒一次闹钟；② "Done today" 放到第 6 张时最后一张被挤扁 → 可以左右滑动，Uber 还没更新的排最前。
     - 更新 Ourea 会停掉后台提醒，重新打开 Ourea 才恢复（08:53:59 更新后前台变成 Chrome，停了不到 1 分钟）。
     - CAACB（Test2，`OWN_DELIVERY`）：10:29:41 入单，当时已登录、停在购物车，显示横幅。播放记录：10:29:45 起响 11 次，每次 4 声，约每 33 秒一次（10:32:06–10:32:39 和 10:33:36 之后在未登录状态也照响）；10:35:40 变成闹钟；10:35:52 接单（10 分钟），到 10:36:44 没有再响。10:35:43 在 PIN 页点了通知，登录后 10:35:50 截图已是线上订单页。接单弹窗问的是做好时间（Ready in how many minutes?）。
     - 闹钟期间打开线上订单页会立刻刷新，多响一次（10:35:47.9 和 10:35:49.1）；不影响接单，没改。
     - CAACB 之后：10:38:42 出发、10:39:25 送达，都是第 1 次成功，Uber FINISHED。
     - DCEC2（Test2，到达时 Ourea 在前台、没登录）：10:50:04 同时响铃和发通知，没登录时 3 轮（约每 33 秒，每轮 4 声），10:51:34 点通知，老板确认**登录后自动打开线上订单页**；登录后又响 2 轮（间隔 28–29 秒，因为打开页面多刷新一次），10:52:21 接单后到 10:52:50 没再响。10:54:29 出发、10:54:40 送达，都是第 1 次成功，Uber FINISHED。
     - 推菜单改在 Test2 测（从没推过，商家配送；Test3 已是 Cael 菜单，不动）：老板 2026-11-30 同意推到 Test2，**还要看过预览、回复“确认推送”才打开同步**。推之前的菜单（1 道 Best Burger $1.00）存在 `C:/goldsky/backup/uber/GSTest-Test2_menu_before_2026-11-30.json`。
     - **推菜单到 Test2：** 老板看过预览、回复“确认推送”后，先确认 Cael 菜单和 Uber 上的菜单都没变，10:57:57 在数据库只打开 Test2 的同步（没用 Cael 页面的开关，字段改法一样），10:58:02 定时任务第 1 次推送成功（`ok: 8 dishes`）。读回核对：14 个 item 的名字、价格、税率、`external_data`、选项组、照片有无、售罄，以及分类、营业时间都一致（Uber 只是返回分类列表的先后不同，`category_ids` 顺序没变），Best Burger 已不在。Test1、Test3 没动。还要下 1 张 Test2 单，看菜能不能和 Cael 对上。
     - 老板反馈（2026-11-30）：提示音**有点小**；Uber 单地图位置对；没接打印机；**出发和送达在 Uber 顾客页上看不出来**（Uber 接口两次都接受了，最后是 FINISHED；沙盒页面本来就不显示，还是正式环境也这样，要问 Uber）。
     - 音量：平板通知、闹钟音量都是 8/15；扬声器输出系数分别是通知 0.089、闹钟 0.141（满音量 1.0）。已改：新订单提示音也走闹钟音量（大约高 4 分贝，平板静音时也会响）；11 项 `OrderAlertTest` 通过，c915758，11:39:59 装到平板；Arke 单 D2 上实测走闹钟通道，输出系数 0.141。主要还是要把闹钟音量调高：老板说调好了，读到的还是 8；老板同意后用 `cmd media_session volume --stream 4 --set 13`，系统记录里收到了命令，但数值没变（原因没查清），没有改权限或直接改系统设置，等老板在平板上调。`dumpsys audio` 的记录用北京时间（比平板时间早 13 小时）。
     - Arke（自己的点餐网页）也测了 1 张：11-30 的 A1（预约 12:45 的配送单，Nuvei 沙盒 $75.42）付款、收据邮件、响铃、接单到送达都正常。K2T 原来不在测试店的配送范围，老板同意后加进 Near（`seed-arke.sql` 也改了）。第 2 张 D2（尽快送达，含小费 $4.84，共 $54.95）也正常。
     - **Arke 订单页 bug（已修，a92e2dd，12:05:01 上线）：** 手机上一到"配送中"就停止刷新，看不到"已送达"；拒单后显示"正在退款"也会停住。用模拟数据在无界面 Chrome 里对比过：旧版都只查 1 次，新版都能更新到最后的状态，然后停止。上线后的真单：D3（$53.07，含小费 $4.66）12:45:08 接单 → 12:46:02 送达；D4（$48.41）12:45:20 拒单（Too busy right now），12:45:22 沙盒付款撤销（`VOIDED`，有撤销交易号），退款邮件显示已发出；服务器给手机的状态分别是 DELIVERED、REJECTED + VOIDED。**手机上有没有自动更新等老板确认。**
     - **老板说 D3 付款失败却有订单：** 用 `getPaymentStatus` 问 Nuvei 沙盒，D3 是 APPROVED，$53.07，交易号、授权码、付款编号都和我们的记录一致，所以进厨房是对的。手机上为什么显示失败还没查清（可能第一次被拒、第二次成功，也可能表单出错；失败的通知只改还没付款的记录，之后付款成功会清掉原因，所以看不出来）。已补一个漏洞：表单没报 APPROVED 时网页不会去问服务器 → 付款、失败、等待确认时每 4 秒查一次我们自己的订单，`paid_at` 有值就打开订单页。无界面 Chrome 用模拟数据对比过：表单报失败但服务器已付款 → 旧版一直停在表单，新版打开订单页；没付款时新旧版都不跳。e9b6338 已推送，13:16:36 确认上线（线上文件和测试过的版本完全一致），拒付卡的真实测试还没做。 桌边付款（`Bill.jsx`）也只认 APPROVED，没改。
     - **误报"没有扣款"的服务器原因（老板同意后已修并上线，`docs/migrations/2026-11-30_arke_pay_confirm.sql` + `arke-pay` v13）：** 在同一个表单里先被拒、再成功时，拒付通知先把付款记成 FAILED，旧的 `confirm` 看到 FAILED 就直接回复失败，**没有问 Nuvei**（用旧代码和模拟数据复现了；D3 是不是这样还没证实）。现在：FAILED 的付款也可以用那一次 Nuvei 查询（每笔仍然最多一次）；只有查询明确说拒付（`declined_at`）或从来没有 Nuvei 会话，才告诉手机失败，其余都是等待确认；查询期间成功通知先到，以成功为准。11 种模拟情况和会回滚的数据库测试都通过；线上代码与本地一致，`verify_jwt` 仍是 false。**沙盒先拒后付还没测。** 付款被记成第二笔（`second_payment`）时仍要人工退款。
     - **桌边付款有同样的问题（老板同意后已修，`docs/migrations/2026-11-30_scan_pay_confirm.sql` + `scan-pay` v9 + `scan-pay-dmn` v8 和 `Bill.jsx` 都已上线）：** ① 误报"没有扣款"：和 Arke 一样，只有 Nuvei 的那一次查询说拒付（`declined_at`）或从来没有会话才说失败；② 拒付通知不再结束付款，只记原因（`dine_online_pay_note`）：付款仍是 OPEN，金额继续预留（最多 15 分钟），直到付款成功、顾客取消或 Nuvei 查询说拒付；③ 入账时锁住账单（以前两笔同时入账可能互相看不到，账单关不上），多付的部分记在 `overpaid_cents`，钱仍在 `dine.payments` 里，Ourea 可以退款，手机显示请给服务员看；④ `Bill.jsx` 在付款、失败、等待确认时每 4 秒查一次我们自己的记录（`scan_pay_status`，不问 Nuvei）。测试：旧代码 15 种模拟情况错 9 种，新代码全对；会回滚的数据库测试通过；无界面 Chrome 对比过新旧账单页 7 种情况。上线时 `dine.online_payments` 是空的。**没测：** 沙盒真单、两笔真正同时入账（只有单事务测试）。**剩下的限制：** 多付没有主动通知店员，顾客关掉页面就要看 Nuvei 后台或账单；超过 15 分钟的旧表单仍可能扣款（会标记）；网上先入账、店员随后在 Ourea 又收一次，这种多付不会标记（`dine_record_payment` 没改）。
     - **2026-12-01 严重问题：平板休眠后读不到新订单（代码已改，还没装到平板）：** 14:02 起日志里一直是 `JWT expired`，提醒服务还在、唤醒锁也显示持有、网络正常，但查订单每次都被拒，来单不会响。登录凭证上次更新是 12:14:31（1 小时有效）。原因：SDK（gotrue-kt 2.6.1）用 `delay()` 定时更新，设备深度休眠时不走（开机约 45 小时，只醒着约 20 小时；醒着时每 48 分钟更新一次，后来隔了 9 小时和 13 小时）。没插电时，熄屏约 5 秒后唤醒锁就失效（12-01 09:05:16、13:54:44；服务没有停，是系统做的，具体哪项功能没查到）。改法：`SupabaseClientProvider` 按真实时间检查，凭证剩不到 5 分钟就自己更新：`ensureAuthenticated()` 和 `invokeFunction()` 调用前，以及醒着时每 15 秒（很多请求不经过前两个，包括刷卡记录）；失败后至少隔 10 秒再试。`SessionRefreshTest` 4 项、`OrderAlertTest` 11 项通过；Ourea、Iris、Wash、Timer 都能编译。**这只能让设备醒来后很快恢复，休眠时仍然收不到订单：平板必须一直插电。** 还没在平板上测。
     - **2026-12-01 插电熄屏来单会响：** 修复版 14:10:15 装到平板（重启本身就更新了凭证，**休眠修复还没证实**）。A1（$51.48）、A2（$34.32）都只有一笔付款（沙盒，是否先用过拒付卡等老板确认；A2 没人接，约 14:31 自动拒单并 `VOIDED`，取消邮件显示已发送）；A1 没接单时熄屏约每 33 秒再响，A2 到达时屏幕熄了约 1 分钟，也响了。老板说手机上看不到 A1：付款后只打开最新的订单，其他订单只在菜单页右上角按钮里 → 订单页加上本机 24 小时内有单号的其他订单，并补存缺少的单号（网上通知先到时手机没拿到）；无界面 Chrome 对比 7 种情况通过，15:12 上线。A1 已取餐（自取流程走完）。
     - 老板 2026-11-30 确认提示音够响（闹钟音量仍是 8/15，通知音量调到 12；D3、D4 按闹钟音量播放，系数 0.141）。给商家用之前要在店里再试听。
     - **还没测：** "Done today" 左右滑动（现在订单不够多，没挤满）、带打印机的小票、Test2 新菜单下单、Arke 自取。
   - **没做：Ready 告诉 Uber。** 读过的公开文档没有出餐接口的路径（猜的两个页面 404；零售指南提到 OrderReady，没说餐厅能不能用）。不猜接口，等 Uber 回复。
   - **接单成功率和销售报表（2026-11-30，迁移 `2026-11-30_uber_eats_report.sql`，`cmp_uber_report`，Cael 线上点单 → Uber Eats 下面的卡片；3 / 7 / 30 天，按总数、每天、每个 Uber 门店）：**
     - Uber 的定义（<https://developer.uber.com/docs/eats/quality-and-performance>，2026-11-30 读）：injection success rate = 已接单 ÷ Uber 推来的订单。目标 99.9%，低于 99% 可能收回接口权限或停掉门店；going-live 页要求试点店至少 3 天达到 98%（只说"至少 3 天"，没说连续）。没说顾客在接单前取消怎么算。
     - 我们的算法：分母是 `online.uber_events` 里的新订单 / 预约单通知（同一单只算一次，按第一次通知的时间、门店时区），没能进系统的也算；分子是我们接了的，接单后再取消也算。Uber 已经完成、店员只是"结束订单"的不算接单。12 分钟内还没处理的先不算。顾客接单前取消算没接成。没到我们服务器的通知、收到时还没关联门店的通知统计不到，**以 Uber 的数字为准**。
     - 销售额 = 接了而且后来没取消的订单的税前菜品金额，不是 Uber 的打款。
     - 23 项回滚测试通过；5 张沙盒真单：接 4、拒 1，销售额 $82.20。
     - 顺便补的漏洞：还没接的 Uber 单，`ubereats-action` 以前允许直接 READY（记成已接单，但没有告诉 Uber）；现在回 `order_new`。Ourea 页面上本来也不显示这个按钮。

## 要老板办的事

1. 把 Client ID 和 Client Secret 存成 Supabase 密钥（`UBER_CLIENT_ID`、`UBER_CLIENT_SECRET`），不要发在聊天里。
2. 向 Uber 要沙盒测试门店（Integration Tech Support：<http://t.uber.com/integration-support>），拿到测试门店号和下测试单的方法。
3. 在 Developer Dashboard 的应用里 **Webhooks** 页面填 Webhook 地址：`https://ttbtxxpnvkcbyugzdqfw.supabase.co/functions/v1/ubereats-webhook`（等第 2 步做好再填也行）。
