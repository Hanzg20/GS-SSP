package com.goldsky.ssp.demovmc.ui

import com.goldsky.ssp.demovmc.Lang

class S(private val l: Lang) {
    private fun t(en: String, fr: String, zh: String) = when (l) { Lang.EN -> en; Lang.FR -> fr; Lang.ZH -> zh }

    val all get() = t("All", "Tout", "全部")
    val drinks get() = t("Drinks", "Boissons", "饮料")
    val snacks get() = t("Snacks", "Collations", "零食")
    val soldOut get() = t("SOLD OUT", "ÉPUISÉ", "售罄")
    val pickHint get() = t("Pick an item, then pay on the card reader", "Choisissez un article, puis payez au terminal", "选好商品，在刷卡机上付款")
    val readerReady get() = t("Card reader ready", "Terminal prêt", "刷卡机就绪")
    val readerFault get() = t("Card reader fault", "Terminal en panne", "刷卡机故障")
    val readerStarting get() = t("Card reader starting", "Démarrage du terminal", "刷卡机启动中")
    val readerOffline get() = t("Card payment offline", "Paiement par carte hors ligne", "刷卡暂不可用")
    val testPrice get() = t("DEMO · every sale charges $0.10", "DÉMO · chaque achat coûte 0,10 $", "演示 · 每笔只扣 $0.10")
    fun pay(m: String) = t("Pay $m", "Payer $m", "支付 $m")
    val back get() = t("Back", "Retour", "返回")
    val cancel get() = t("Cancel", "Annuler", "取消")
    val payOffline get() = t("Card payment is not available right now", "Le paiement par carte n'est pas disponible", "暂时无法刷卡")
    val wallets get() = t("Contactless · Chip · Mobile wallet", "Sans contact · Puce · Portefeuille mobile", "闪付 · 插卡 · 手机钱包")
    val payOnReader get() = t("Pay on the card reader", "Payez au terminal", "请在刷卡机上付款")
    val tapInsertSwipe get() = t("Tap, insert or swipe your card", "Approchez, insérez ou glissez votre carte", "挥卡、插卡或刷卡")
    val cardFirst get() = t("Present your card on the reader first", "Présentez d'abord votre carte", "请先在刷卡机上出示卡片")
    val starting get() = t("Getting the reader ready…", "Préparation du terminal…", "正在准备刷卡机…")
    val cancelling get() = t("Cancelling…", "Annulation…", "正在取消…")
    val total get() = t("Total", "Total", "合计")
    val approved get() = t("Approved", "Approuvé", "支付成功")
    val vending get() = t("Vending your item…", "Distribution en cours…", "正在出货…")
    fun enjoy(name: String) = t("Enjoy your $name!", "Bonne dégustation : $name !", "请享用 $name！")
    val takeItem get() = t("Please take your item from the bin below", "Prenez votre article dans le bac ci-dessous", "请从下方取货口取走商品")
    val reportedFailed get() = t("Demo: vend reported as failed, the reader refunds the card", "Démo : distribution signalée en échec, le terminal rembourse", "演示：已上报出货失败，刷卡机会退款")
    val notCompleted get() = t("Payment not completed", "Paiement non effectué", "支付未完成")
    val noCard get() = t("No card was presented in time.", "Aucune carte présentée à temps.", "没有在规定时间内刷卡。")
    val declined get() = t("The card was not accepted, or the payment was cancelled on the reader.", "La carte n'a pas été acceptée ou le paiement a été annulé sur le terminal.", "卡没有通过，或已在刷卡机上取消。")
    val cancelled get() = t("The purchase was cancelled.", "L'achat a été annulé.", "已取消购买。")
    val offline get() = t("The card reader is not available. No item was vended.", "Le terminal n'est pas disponible. Aucun article distribué.", "刷卡机不可用，没有出货。")
    val badPrice get() = t("This price can't be sent to the card reader.", "Ce prix ne peut pas être envoyé au terminal.", "这个价格无法发送给刷卡机。")
    val notCharged get() = t("You have not been charged.", "Aucun montant n'a été prélevé.", "没有扣款。")
    val attractTitle get() = t("Ice-cold drinks & snacks", "Boissons fraîches et collations", "冰爽饮料 · 美味零食")
    val touchToStart get() = t("Touch to start", "Touchez pour commencer", "轻触屏幕开始")
    val seconds get() = t("s", "s", "秒")
}
