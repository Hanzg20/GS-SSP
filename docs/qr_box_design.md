# Aegis QR 设计草案

2026-12-07 草案（第 1 期已做，见 `docs/system_architecture.md` v2.71；与本稿不同处以架构文档 §25 为准：命令放在付款单里、不另设命令表，盒子密钥存原值而非哈希，Apple Pay / Google Pay 未开）。对标 WeVend PayQR：一块便宜的小控制板装进机器，机器上贴一张二维码，顾客用手机付款后控制板启动机器，不需要刷卡终端。产品名 **Aegis QR**（店主 2026-12-07 定，Aegis 系列）；机器里的硬件叫"扫码盒"，技术标识沿用 `qrbox`。 架构摘要见 `docs/system_architecture.md` §25 / v2.71。

## 老板定下的方向（2026-12-07）

- 做 B 方案：独立的扫码盒，不只是在现有 Aegis 终端上加"手机付"。
- 收款走 Nuvei（线上收款已经在 Ourea Scan / Arke 跑通）。

## 定位

- **低价入门**：给不想买刷卡终端的小运营商，或者给已有投币机加一种付款方式。
- **替代不了刷卡终端**：手机网页付款只能用信用卡、Visa/Mastercard 借记卡、Apple Pay、Google Pay，**不能用 Interac 借记卡**。加拿大习惯刷 Interac 的顾客付不了。
- **适合的机器**：先做脉冲启动的机器，比如洗车位、吸尘、充气、洗衣机投币口、按摩椅、儿童摇摇车。MDB 售货机放到第 4 期。

## 现有可复用的部分

| 已有 | 用在哪 |
|---|---|
| `_shared/nuvei-checkout.ts`：`openOrder` / `getPaymentStatus` / `verifyDmn` / `voidOrRefund` | 开单、确认、撤销，全部照用 |
| `scan-pay` / `scan-pay-dmn` / `arke-sweep` | 新函数照这几个的结构写 |
| `web/ourea-scan`：扫码进页、Simply Connect、语言包（zh/en/fr/ar） | 顾客页面多一个入口 `?q=<token>` |
| `merchant_acquirer_accounts` | 门店自己的 Nuvei 账户 |
| `devices` + Cael 设备列表、告警、Test simulator | 扫码盒也登记在 `devices`，Cael 直接列出来 |
| `products`（`vertical_type` + `attributes`） | 套餐：价格、脉冲数、分钟数 |
| Wash 的脉冲参数（例如 25¢ × 500 ms） | 控制板的脉冲设置照搬 |
| `tools/flex-controller-sim` | 照它写一个扫码盒模拟器，第 1 期不用硬件就能测 |
| Wash VIP / 优惠券 | 第 3 期的充值余额 |

## 架构

```
顾客手机 ──扫码──> web/ourea-scan ?q=<token>
                    │ open / confirm
                    v
              qrbox-pay ──> Nuvei（开单、查状态）
                    ^            │ DMN
              qrbox-pay-dmn <────┘
                    │ 付款确认 = PAID
                    v
              qrbox.payments ──启动命令──> qrbox-link <──HTTPS── 扫码盒（ESP32）
                    ^                                            │ 发脉冲
                    └──────────── 回报 STARTED ───────────────────┘
              qrbox-sweep（定时）：超时没回报的 → Nuvei 撤销 → VOIDED
```

### 一笔付款的状态

| 状态 | 什么时候 |
|---|---|
| OPEN | 顾客选了套餐，Nuvei 开好单 |
| PAID | Nuvei 在服务器端确认（DMN 或 `getPaymentStatus`），**手机说付了不算** |
| SENT | 已经把启动命令交给扫码盒 |
| STARTED | 扫码盒回报"脉冲已发出"，钱才算收下 |
| VOIDED | PAID/SENT 之后 20 秒内没收到 STARTED，由 `qrbox-sweep` 自动撤销（结算前 void，之后 refund） |
| FAILED / CANCELLED | 付款失败，或顾客关掉了付款页 |

原则与 Aegis 一致：**扣了钱机器没启动的情况绝不允许**。

### 付款前检查

- 扫码盒 `last_seen` 超过 60 秒：页面显示"机器离线"，不让付款。
- 同一台机器有一笔 PAID/SENT 还没结束：不让开第二笔，与 Wash 的防重复付款同一思路。

### 扫码盒和云端怎么通信

建议**全部走 HTTPS 调 Edge Function `qrbox-link`**，不让控制板直接连 Supabase：

- **心跳加取命令**：每 3 秒发一次 `poll`，带上序号；有待执行的启动命令就在回复里带回。这样启动延迟最多 3 秒左右，可以接受。
- **回报**：`ack {payment_id, result}`，带重发，服务器按 `payment_id` 去重。
- **身份**：出厂时写入 SN 和每台一个的密钥，请求用 HMAC 签名加时间戳防重放；数据库只存密钥的哈希。
- **为什么不用 Realtime/MQTT**：ESP32 上跑 Supabase Realtime 的 Phoenix 协议比较重，MQTT 又要另外架一个服务。先用轮询，量大了再换 MQTT。
- **成本**：每台每 3 秒一次调用，每天约 2.9 万次。台数多了要算 Edge Function 调用费；必要时空闲时改成 10 秒一次，顾客打开付款页后再加快。

## 硬件：EdgeNexus（店主 2026-12-07 确认）

扫码盒就用 GoldSky 自己的 **EdgeNexus** 网关（`C:\workspace\gs-EdgeNexus`，ESP32-S3，3 路继电器、2 路光耦输入、OLED、看门狗，已有轮询云端命令和脉冲控制的固件）。不另买继电器板，不从头写固件。要改的地方见 `docs/system_architecture.md` §25.8：改走 `qrbox-link`、启用 HMAC、发出脉冲立刻回报、命令过期不执行、启动命令不进断网补传、关掉 PAX 部分、加 4G 版。

- **二维码**：每台一张固定码，内容是 `<网站>/?q=<qr_token>`。码泄露了也没关系，付款前还要检查是否在线、有没有进行中的单。
- **待确认**：手上有几块实物；4G 模块型号；户外外壳和低温。

## 数据

按 `docs/database_design.md`：新开 schema `qrbox`，只通过 `public.qrbox_*` RPC 访问；交易进自己的表，不写别的行业的交易表。

- `public.devices`：扫码盒登记在这里，`vertical_type = 'QRBOX'`，Cael 设备列表直接显示（新列记得 GRANT SELECT 给 authenticated）。
- `qrbox.boxes`：`device_sn`、`qr_token`、`secret_hash`、脉冲设置、固件版本、`last_seen`、最后一次轮询序号。
- `public.products`：`vertical_type = 'QRBOX'`；`attributes` 里存 `pulses`、`minutes`、`output`。
- `qrbox.payments`：上面的状态机，加上 Nuvei 的 `session_token` / `order_id` / `transaction_id`、金额、套餐、各状态时间。
- `qrbox.commands`：待执行的启动命令和回报结果（不用 `device_commands`，那张表是给 Android 终端的远程命令）。

## Edge Functions

| 函数 | 谁调用 | 做什么 |
|---|---|---|
| `qrbox-pay` | 顾客页面（不登录，`qr_token` 当凭证） | `info`（机器名、在线状态、套餐）/ `open` / `confirm` / `cancel` |
| `qrbox-pay-dmn` | Nuvei | 验签 → PAID → 生成启动命令 |
| `qrbox-link` | 扫码盒（HMAC） | `poll` / `ack` / `hello`（开机上报版本） |
| `qrbox-sweep` | 定时任务 | 超时撤销；60 秒没心跳 → Cael 告警 |

## 顾客页面

- 打开就是机器名加 2 到 4 个大套餐按钮，Aegis 风格：大字、粗体、不放小字说明。
- 付款用 Simply Connect，优先显示 Apple Pay / Google Pay。
- 启动后显示倒计时（按套餐分钟数），并提示"机器没启动？钱会自动退回"。
- Nuvei 要求填邮箱：沿用 Scan 的做法，只转给 Nuvei，不存。

## Cael

- 设备列表多一种"扫码盒"：在线状态、固件版本、最后心跳。
- 每台的设置：脉冲宽度、间隔、每套餐的脉冲数；打印二维码。
- 套餐编辑：沿用产品编辑。
- 交易：进现有交易监控和日报。
- Test simulator：新增"扫码盒"一类，模拟盒子收命令、回报或不回报（测试自动撤销）。付款照常是真的，金额用 $0.10。

## 分期

1. **云端和网页（不用硬件）**：迁移、四个函数、顾客页面、Cael 设置；用模拟器（`tools/qrbox-sim`）代替盒子。测试：Nuvei 沙箱，再用 $0.10 真实付款；包括"不回报 → 自动撤销"。
2. **样机**：EdgeNexus 板 + Aegis QR 模式固件，先在桌上接 LED，再接一台测试机器（不用 253/254 现场的机器）。测试断网、断电、重复回报。
3. **充值余额**：一次充 $10 或 $20，以后每次扫码直接扣，避开小额线上手续费；复用 Wash 的 VIP 和优惠券。
4. **MDB**：给售货机用的 MDB 无现金外设版本。

## 要老板定的事

1. **EdgeNexus**：手上有几块实物，什么时候要 4G 版。
2. **Nuvei 线上收款费率**：每笔固定费会决定 $2 小单划不划算，以及第 3 期要不要提前做。
3. **第一个试点**：哪台机器、哪个客户。
4. **卖法**：一次性卖盒子，还是低价甚至免费给、按月收费或按交易抽成。
