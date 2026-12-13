# 售货机三种模式（总览）

2026-12-12 起草（店主要求"三种模式分别写详细设计"）。三种模式共用同一套后台：Cael、`devices`、`products`、交易记录、VIP、优惠券、告警邮件、远程锁定。区别只在**谁选货、谁出货、怎么知道拿走了什么**。

| | 模式一：刷卡器 | 模式二：自有整机 | 模式三：Aegis Grab（AI 开门柜） |
|---|---|---|---|
| 文档 | [mode1_card_reader.md](mode1_card_reader.md) | [mode2_own_machine.md](mode2_own_machine.md) | [mode3_aegis_grab.md](mode3_aegis_grab.md) |
| 机器的大脑 | 售货机原主板（VMC） | **我们**（Aegis 终端） | 柜子厂家的识别系统 + 我们 |
| 顾客在哪选货 | 售货机键盘 | Aegis 屏幕 | 开门后直接拿 |
| 出货 / 取货 | 原主板转电机 | 我们发指令给货道驱动板 | 顾客自己拿 |
| 怎么知道成没成 | MDB Vend Success / Failure | 掉货检测（光幕） | 重力 / 视觉识别出清单 |
| 收钱方式 | 消费（先选货）或预授权（先刷卡） | 消费，出货成功才算 | **只能预授权**，关门后按清单扣 |
| 现有代码 | Aegis Vend，基本做完 | Aegis Flex 的选货和付款 + 新的串口驱动 | Aegis Flex v1.1 的"按拿走的量扣款" + 新的识别接口 |
| 卖给谁 | 已有售货机的运营商（Vend Pro 等） | 我们自己的点位 / 主板坏了的旧机 | 写字楼、健身房、酒店、宿舍等室内点位 |
| 难度 | 低（剩下真机验证） | 中（硬件对接、货道维护） | 高（识别准确率、售后争议） |

## 建议顺序

1. **模式一先落地**：代码已基本完成，用 YL-MDB232 盒子（2026-12-12 到货）把 MDB 线上的流程测透，再上 Vend Pro 试点。
2. **模式二、模式三一起调研硬件**：都要找国内厂家（货道驱动板 / AI 开门柜），问的问题列在各自文档的"给厂家的问题"一节。两者在软件上都是 Aegis Flex 的"控制器"思路，做完一个，另一个能复用大半。
3. 卖得动哪个，就先做哪个的样机。

## 已开发（2026-12-12，店主："把能开发的先都开发出来"）

| 模式 | 已做 | 还差（要别人或真机） |
|---|---|---|
| 一 · Aegis Vend | 每笔交易按售货机报的货号对上 Cael 商品（`attributes.slot` → `product_id`，货号存 `vend_result.slot`）；售货机离开 MDB 总线 10 分钟 → `VEND_MACHINE_OFFLINE` 告警邮件（恢复再发一条） | YL-MDB232 协议文档（卖家）→ 写 `tools/mdb232-vmc`；255 上跑 12 项测试（含 Interac 预授权） |
| 二 · 自有整机（在 Aegis Flex 里） | `SlotBoardController`：我们自己的驱动板协议 **GS-SLOT v1**（`docs/partner/gs_slot_board_protocol.md`），走终端串口（`serial:9600`）或 TCP（`board://ip:port`）；一件一个 VEND，掉货光幕说了算；卡货 / 没掉 → 停用该货道、换同款的其他货道（Cael 商品「同款的其他货道」= `attributes.slots`）；VEND 没有结果就停，只收确认掉了的；技术员面板：选驱动板、货道测试（不收款）、清除故障货道；驱动板 10 分钟无应答告警；模拟器 `tools/slot-board-sim`；10 个单元测试 | 买一块驱动板（或让厂家按 GS-SLOT 改固件 / 给我们协议写适配）；Q3mini 哪个串口接驱动板要在真机上确认 |
| 三 · Aegis Grab | 新应用 `app/aegis-grab` + `feature/grab`（复用 Flex 的预授权）：固定冻结 $15 → 开门 → 关门识别 → 只扣确定的部分、最多 $15；不确定 / 未知商品 / 超额 / 没结果进审核；会话日志 + 按 session_id 恢复（24 小时没结果就释放）；门开 1 分钟语音、3 分钟告警；柜子接口 `docs/partner/grab_controller_api.md`；模拟器 `tools/grab-sim`；数据库 schema `grab`（已上线，回滚测试通过）；Cael「IoT › Aegis Grab」审核页 + 商品类型 GRAB（填 SKU）；8 个单元测试；模拟器上整套流程跑通 | 找开门柜厂家（按我们的接口，或给我们他们的接口写适配）；VIP 余额付款、电子小票二维码、库存 / 损耗报表 后做 |

## 三种模式共同的规矩

- **不出货就不收钱**（系统总原则）：预授权释放 / 消费撤销，撤不掉的记 PAID / FAILED 上 Cael 人工处理。
- **记账在问卡之前**：先写本地 PENDING，崩溃、断电后由恢复程序退钱。
- **Nuvei 限制**（WizarPOS / Nuvei 2026-11 的答复，见 §20）：无人值守版终端没有 Refund / Void，只有 Reversal；预授权完成（AuthCompletion）后不能撤销；Interac 借记卡部分完成时，剩余冻结 7–10 天才回到顾客账户。
- **测试金额 $0.10**，真卡测试前先截图确认。
- 应用（店主 2026-12-12 定）：模式一 = Aegis Vend（已有）；模式二 = Aegis Flex（已有）里多一种"串口驱动板"控制器，先不单独成应用；模式三 = 新应用 **Aegis Grab**。
