// Emails terminal faults (app_error_logs CRITICAL / WARNING) to operations,
// service@goldsky.ca (owner, 2026-12-09).
//
// Caller: trigger app_error_logs_alert_mail (docs/migrations/2026-12-09_alert_email.sql)
// POSTs {type: 'INSERT' | 'RECOVERED', record} here via pg_net with header
// `x-alert-secret` (Vault `alert_webhook_secret` = function secret
// ALERT_WEBHOOK_SECRET). RECOVERED = a DEVICE_OFFLINE row resolved by
// device_offline_sweep because the terminal is heard from again.
// Recipients are set in Cael (Devices > fault email): ops_alert_email_to answers
// GoldSky operations' list (never for test orgs '测试 · ...') plus the merchant's
// own, each with its own WARNING / offline switches
// (docs/migrations/2026-12-09_alert_email_settings.sql). verify_jwt is OFF (config.toml):
// the caller is the database, not a signed-in user, so that shared secret is
// the only thing keeping this endpoint from being used to send mail.
//
// Mail goes out over SMTP -- the same account configured for Supabase Auth
// emails, but Auth's SMTP settings aren't readable from functions, so the
// same values are set again as function secrets:
//   SMTP_HOST, SMTP_PORT, SMTP_USER, SMTP_PASS, SMTP_FROM
//   ALERT_EMAIL_TO   only if the settings can't be read (comma-separated; default service@goldsky.ca)
//   ALERT_WEBHOOK_SECRET
import { createClient } from "https://esm.sh/@supabase/supabase-js@2";
import nodemailer from "npm:nodemailer@6.9.14";

// Same plain-words explanations Cael shows (DeviceAlertsPanel / translations.ts).
const DESCRIPTIONS: Record<string, string> = {
  VOID_AND_REFUND_FAILED: "出货失败且自动撤销/退款均失败：客户已扣款，请在慧银商户后台退款（免刷卡）",
  HARDWARE_PULSE_FAIL: "洗车出货失败（已尝试自动撤销）",
  HARDWARE_PARTIAL_DISPENSE: "洗车只出了部分脉冲：客户服务不足额，需人工处理",
  TIMER_OUTPUT_START_FAIL: "按时服务未能启动（已尝试自动撤销）",
  TIMER_OUTPUT_PARTIAL: "按时服务只发出部分投币脉冲：客户时长可能不足，需人工处理",
  PENDING_APPROVED_REVERSAL_FAILED: "崩溃遗留的已扣款交易自动撤销失败（多为已结算）：请在慧银商户后台退款（免刷卡）",
  PENDING_APPROVED_REVIEW: "银行已扣款但设备未确认启动：请核实，需要时补偿或人工退款",
  PENDING_UNRESOLVED: "交易状态超过 24 小时无法确认：需人工核对",
  MANUAL_REFUND_NEEDED: "已扣款但服务未完成（自动退款已关闭）：请人工退款或发补偿券",
  BATCH_CLOSE_GAVE_UP: "每日结算连续失败：资金未结算，需人工处理",
  BATCH_CLOSE_FAILED: "结算失败（将自动重试）",
  CARD_READER_FAULT: "读卡/支付服务故障：终端无法刷卡",
  IDTECH_HARDWARE_FAULT: "读卡/支付服务故障：终端无法刷卡",
  SCANNER_FAULT: "扫码器无法启动：顾客扫不了优惠券和会员码",
  VIP_LOAD_REJECTED: "VIP 充值被服务器拒绝，已自动撤销付款",
  VIP_LOAD_UNCONFIRMED: "VIP 充值未确认：顾客已付款，终端未收到入账结果",
  APP_CRASH: "终端应用崩溃（已自动重启）",
  DEVICE_OFFLINE: "终端掉线：30 分钟没有心跳（断网 / 断电 / 死机），顾客可能无法付款",
  NETWORK_OFFLINE: "终端曾断网（现已恢复），断网期间不收款",
  KIOSK_COVERED_AT_BOOT: "开机后终端应用没在最前面（被别的界面挡住）",
  KIOSK_FOCUS_LOST: "终端应用被别的界面挡住超过 10 秒",
  VEND_MACHINE_OFFLINE: "售货机 10 分钟没有在 MDB 线上应答：顾客无法刷卡（查 MDB 线、售货机电源和刷卡器设置）",
  VEND_SLOT_FAULT: "售货机货道故障：已停卖该货道，请检查电机和掉货光幕",
  FLEX_BOARD_OFFLINE: "货道驱动板 10 分钟没有应答：整机暂停销售",
  GRAB_REVIEW: "开门柜有订单等待人工审核（识别不确定或没有结果）",
  GRAB_DOOR_OPEN: "开门柜的门开着超过 3 分钟",
  GRAB_CABINET_OFFLINE: "开门柜的识别系统 10 分钟没有应答：暂停销售",
};

const CAEL_URL = "https://cael.si-sky.com";

// One mail per device + code per window, so a flapping fault doesn't flood.
const DEDUPE_MINUTES = 30;

Deno.serve(async (req: Request) => {
  if (req.method !== "POST") return new Response("Method Not Allowed", { status: 405 });

  const secret = Deno.env.get("ALERT_WEBHOOK_SECRET");
  if (!secret || req.headers.get("x-alert-secret") !== secret) {
    return new Response("forbidden", { status: 403 });
  }

  const payload = await req.json().catch(() => null);
  const alert = payload?.record;
  const recovered = payload?.type === "RECOVERED";
  if (!alert || (payload?.type !== "INSERT" && !recovered)) return new Response("ignored", { status: 200 });
  if (alert.severity !== "CRITICAL" && alert.severity !== "WARNING") return new Response("not a fault", { status: 200 });
  // A terminal reports NETWORK_OFFLINE ("no network for Ns") on every reconnect. Mail it only for an
  // outage of 30 min or more, the same bar as DEVICE_OFFLINE (owner 2026-12-10: a 10-min router
  // restart mailed). Shorter ones stay in Cael.
  if (alert.error_code === "NETWORK_OFFLINE") {
    const secs = Number(/no network for (\d+)s/.exec(String(alert.stack_trace ?? ""))?.[1] ?? NaN);
    if (Number.isFinite(secs) && secs < 30 * 60) return new Response("short outage", { status: 200 });
  }

  const supabase = createClient(Deno.env.get("SUPABASE_URL")!, Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!);

  // Covered after boot but the kiosk screen is in front again: nothing to do, no mail (owner 2026-12-10).
  // "back in front" = the guard brought it back itself. Otherwise (e.g. it stood back because the screen
  // was touched) the terminal's own word decides: kiosk_in_front reported true around or after the alert;
  // waits up to 20 s for a fresher one (pg_net gives the call 30 s).
  if (!recovered && alert.error_code === "KIOSK_COVERED_AT_BOOT") {
    if (String(alert.stack_trace ?? "").includes("back in front")) return new Response("back in front", { status: 200 });
    const since = new Date(alert.created_at ?? Date.now()).getTime() - 60_000;
    for (let i = 0; i < 3; i++) {
      const { data: d } = await supabase.from("devices")
        .select("kiosk_in_front, kiosk_front_reported_at").eq("sn", alert.device_sn).maybeSingle();
      const at = d?.kiosk_front_reported_at ? new Date(d.kiosk_front_reported_at).getTime() : 0;
      if (d?.kiosk_in_front === true && at >= since) return new Response("in front", { status: 200 });
      if (d?.kiosk_in_front === false && at >= since + 60_000) break;
      if (i < 2) await new Promise((r) => setTimeout(r, 10_000));
    }
  }

  const { data: device } = await supabase
    .from("devices")
    .select("sn, alias, org_id, loc_id, organizations(name), locations(name, address)")
    .eq("sn", alert.device_sn)
    .maybeSingle();
  const org = (device as any)?.organizations?.name ?? "";

  const { data: to, error: toErr } = await supabase.rpc("ops_alert_email_to", {
    p_device_sn: alert.device_sn, p_severity: alert.severity, p_code: alert.error_code,
  });
  // Settings unreadable: still tell operations rather than lose a fault mail.
  const recipients: string[] = toErr
    ? (Deno.env.get("ALERT_EMAIL_TO") ?? "service@goldsky.ca").split(",").map((x) => x.trim())
    : (to ?? []);
  if (toErr) console.error(`[alert-notify] recipients unreadable, using fallback: ${toErr.message}`);
  if (recipients.length === 0) return new Response("no recipients", { status: 200 });

  const since = new Date(new Date(alert.created_at).getTime() - DEDUPE_MINUTES * 60_000).toISOString();
  const { data: recent } = await supabase
    .from("app_error_logs")
    .select("id")
    .eq("device_sn", alert.device_sn)
    .eq("error_code", alert.error_code)
    .eq("severity", alert.severity)
    .gte("created_at", since)
    .lt("id", alert.id)
    .limit(1);
  if (!recovered && recent && recent.length > 0) {
    console.log(`[alert-notify] ${alert.device_sn} ${alert.error_code} already mailed within ${DEDUPE_MINUTES} min`);
    return new Response("deduplicated", { status: 200 });
  }

  const deviceName = device?.alias || alert.device_sn;
  const loc = (device as any)?.locations;
  const when = new Date(alert.created_at).toLocaleString("zh-CN", { timeZone: "America/Toronto" });
  const what = DESCRIPTIONS[alert.error_code] ?? alert.error_code;

  const level = alert.severity === "CRITICAL" ? "告警" : "提醒";
  const subject = recovered
    ? `[GoldSky 恢复] 终端已重新上线 — ${deviceName}${org ? ` (${org})` : ""}`
    : `[GoldSky ${level}] ${what} — ${deviceName}${org ? ` (${org})` : ""}`;
  const back = recovered
    ? new Date(alert.resolved_at ?? Date.now()).toLocaleString("zh-CN", { timeZone: "America/Toronto" })
    : null;
  const text = [
    recovered ? `终端已重新上线：${back}（多伦多时间）` : null,
    `${recovered ? "掉线告警时间" : "时间"}：${when}（多伦多时间）`,
    `设备：${deviceName}（SN ${alert.device_sn}）`,
    org ? `商户：${org}` : null,
    loc ? `门店：${loc.name ?? ""} ${loc.address ?? ""}`.trim() : null,
    `${recovered ? "原告警" : level}：${what}`,
    `代码：${alert.error_code}`,
    alert.stack_trace ? `详情：${String(alert.stack_trace).slice(0, 1000)}` : null,
    "",
    recovered
      ? `掉线告警已自动标为已处理。掉线期间的交易请到 Cael（${CAEL_URL}）核对。`
      : `请到 Cael（${CAEL_URL}）设备管理页处理，处理后标记为已处理。`,
  ].filter((l) => l !== null).join("\n");

  const port = Number(Deno.env.get("SMTP_PORT") ?? "465");
  const transport = nodemailer.createTransport({
    host: Deno.env.get("SMTP_HOST"),
    port,
    secure: port === 465,
    auth: { user: Deno.env.get("SMTP_USER"), pass: Deno.env.get("SMTP_PASS") },
    connectionTimeout: 8000,
    greetingTimeout: 8000,
    socketTimeout: 15000,
  });

  try {
    await transport.sendMail({
      from: Deno.env.get("SMTP_FROM") ?? Deno.env.get("SMTP_USER"),
      to: recipients,
      subject,
      text,
    });
  } catch (e) {
    console.error(`[alert-notify] send failed for alert ${alert.id}: ${e}`);
    return new Response("send failed", { status: 500 });
  }
  console.log(`[alert-notify] mailed alert ${alert.id} (${recovered ? "RECOVERED " : ""}${alert.error_code}, ${alert.device_sn}) to ${recipients.length}`);
  return new Response("sent", { status: 200 });
});
