package com.expressradar.hyper.capture

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.expressradar.hyper.data.local.CaptureSwitch
import com.expressradar.hyper.data.local.SourceType
import com.expressradar.hyper.data.local.UserPreferences
import com.expressradar.hyper.data.repository.ExpressRepository
import com.expressradar.hyper.data.repository.Observation
import com.expressradar.hyper.radar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class ExpressNotificationListenerService : NotificationListenerService() {
    private val inbox by lazy {
        NotificationInbox(ownPackage = packageName, dropped = dropped, instances = radar.notificationInstances)
    }
    private var consumer: Job? = null

    override fun onCreate() {
        super.onCreate()
        consumer = radar.scope.launch {
            radar.prepareDatabase()
            inbox.consume(radar.repository, radar.prefs::current)
        }
    }

    override fun onListenerConnected() {
        val active = activeNotifications ?: return
        inbox.backfill(active)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        inbox.offer(sbn)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        inbox.remove(sbn)
    }

    override fun onDestroy() {
        consumer?.cancel()
        inbox.cancel()
        super.onDestroy()
    }

    companion object {
        private val dropped = AtomicLong()
        val droppedNotificationCount: Long get() = dropped.get()
    }
}

internal data class NotificationIdentity(val key: String, val postTime: Long) {
    constructor(sbn: StatusBarNotification) : this(sbn.key, sbn.postTime)
}

internal sealed interface NotificationEvent {
    data class Removed(val identity: NotificationIdentity) : NotificationEvent
    data class Reconciled(val active: Map<String, Long>) : NotificationEvent
}

internal data class IncomingNotification(
    val identity: NotificationIdentity,
    val packageName: String,
    val title: String?,
    val text: String?,
    val bigText: String?,
    val lines: List<String>,
    val omittedLines: Boolean
) : NotificationEvent {
    internal fun parse(customRules: List<CustomPickupRule>): ParsedNotification {
        val fragments = fragments()
        if (fragments.none(String::isNotBlank)) return ParsedNotification(emptyList(), emptyList())
        val normalized = fragments.map(::normalizeRuleLiteral)
        if (normalized.any(loginOrFees::containsMatchIn)) return ParsedNotification(emptyList(), emptyList())
        val alipay = packageName == ALIPAY
        val incomplete = omittedLines || normalized.any { TRUNCATED_TEXT_BOUNDARY in it }
        if (alipay && (incomplete || normalized.any { financial.containsMatchIn(it) || alipayCredential.containsMatchIn(it) })) {
            return ParsedNotification(emptyList(), emptyList())
        }
        val transportTitle = alipay && title?.let(transport::containsMatchIn) == true
        val credentials = fragments.flatMap(SmsPickupParser::notificationCredentials).toSet()
        val templates = if (incomplete) emptyList() else customRules
        val fragmentsWithFields = (listOfNotNull(bigText, text) + lines + listOfNotNull(title)).distinct().mapNotNull { fragment ->
            val input = normalizeRuleLiteral(fragment)
            if (alipay && !transportTitle && !transport.containsMatchIn(input)) return@mapNotNull null
            val fields = SmsPickupParser.parseNotificationField(fragment, templates, credentials)
            if (fields.isEmpty()) null else fragment to fields
        }
        val matches = fragmentsWithFields.flatMap { it.second }
        val ambiguous = fragmentsWithFields.map { it.second }.filter { fields ->
            fields.mapNotNull { it.pickupCode }.distinct().size > 1 ||
                fields.mapNotNull { it.trackingNumber }.distinct().size > 1
        }.flatten()
        val ambiguousCodes = ambiguous.mapNotNull { it.pickupCode }.toSet()
        val conflictingNumbers = matches.filter { it.pickupCode != null && it.trackingNumber != null }
            .groupBy { it.trackingNumber }.filterValues { pairs -> pairs.map { it.pickupCode }.distinct().size > 1 }
            .keys
        val ambiguousNumbers = ambiguous.mapNotNull { it.trackingNumber }.toSet() + conflictingNumbers
        val pickups = matches.filter { it.pickupCode != null }.map {
            if (it.pickupCode in ambiguousCodes || it.trackingNumber in ambiguousNumbers) {
                it.copy(trackingNumber = null, confirmedCarrierCode = null)
            } else it
        }
        val paired = pickups.filter { it.trackingNumber != null }.groupBy { it.pickupCode }
        val withStation = pickups.filter { it.pickupStation != null }.map { it.pickupCode }.toSet()
        val distinct = pickups.filter { value ->
            value.trackingNumber != null || (
                (value.pickupStation != null || value.pickupCode !in withStation) &&
                    paired[value.pickupCode].orEmpty().none {
                        it.pickupStation == null || value.pickupStation == null || it.pickupStation == value.pickupStation
                    }
                )
        }.distinctBy { it.pickupCode to (it.trackingNumber ?: it.pickupStation) }
        return ParsedNotification(distinct, fragmentsWithFields)
    }

    fun fields(customRules: List<CustomPickupRule>): List<CaptureFields> = parse(customRules).pickups

    // Keep the opaque content version compatible with installed notification sessions.
    fun contentVersion(): String = fingerprintOf(fragments().joinToString("\n").take(SmsPickupParser.MAX_TEXT))

    private fun fragments(): List<String> = (listOfNotNull(title, text, bigText) + lines).distinct()

    companion object {
        const val ALIPAY = "com.eg.android.AlipayGphone"
        private val loginOrFees = Regex("登录|登陆|注册验证|身份验证|账号验证|安全验证|缴费|运费待付|运费支付|支付运费|待支付运费|费用待支付|取件需付")
        private val alipayCredential = Regex("验证码|校验码|动态口令|动态密码")
        private val financial = Regex(
            "收款|付款|转账|账单|扣款|余额|花呗|借呗|消费|支付成功|支付失败|支付验证码|支付密码|待支付|" +
                "交易|退款|入账|到账|红包|优惠券|营销|领券|理财|资金|信用卡|银行卡|活动优惠|金额|[¥￥]|" +
                "免密支付|代扣|提现|充值|账务|分期|账期|还款|结清|实付|应付|基金|满减|" +
                """(?:[¥￥$]|USD|CNY|RMB|HKD|EUR)[ \t]*\d|""" +
                """(?<!\d)\d+(?:\.\d{1,2})?[ \t]*(?:元|美元|港币|欧元)|[0-9][0-9,. \t]*元|人民币""",
            RegexOption.IGNORE_CASE
        )
        private val transport = Regex("菜鸟|丰巢|驿站|快递|快件|包裹|运单|物流|派送|取件码|取货码|货架码|开柜码")
    }
}

// Old rows hash the extracted city inside the content fingerprint. Try possible city
// spans only against an existing instance's ledger, including events whose parcel was deleted.
internal class ParsedNotification(
    val pickups: List<CaptureFields>,
    private val fragments: List<Pair<String, List<CaptureFields>>>
) {
    fun legacyFingerprints(version: String, code: String): Sequence<String> = sequence {
        val all = fragments.flatMap { it.second }
        val split = all.mapNotNull { it.pickupCode }.distinct().size > 1 ||
            all.mapNotNull { it.trackingNumber }.distinct().size > 1
        for ((fragment, fields) in fragments) {
            for (match in fields.filter { it.pickupCode == code }) {
                val legacy = if (split) match.copy(confirmedCarrierCode = null, trackingNumber = null) else match
                yield(fingerprintOf(version, legacy.fingerprint()))
                for (run in hanText.findAll(fragment)) {
                    for (start in run.range) {
                        for (length in 2..minOf(4, run.range.last - start + 1)) {
                            val alternative = legacy.copy(nodeCity = fragment.substring(start, start + length))
                            yield(fingerprintOf(version, alternative.fingerprint()))
                        }
                    }
                }
            }
        }
    }

    private companion object {
        val hanText = Regex("\\p{IsHan}+")
    }
}

internal class NotificationInbox(
    private val capacity: Int = 32,
    private val ownPackage: String = "com.expressradar.hyper",
    private val dropped: AtomicLong = AtomicLong(),
    private val instances: NotificationInstances = NotificationInstances()
) {
    // Bound queued bodies. Lifecycle events carry only identities and must keep their
    // ordering even when posted bodies overflow.
    private val queue = Channel<NotificationEvent>(Channel.UNLIMITED)
    private val pending = AtomicInteger()
    private val closed = AtomicBoolean()
    val droppedCount: Long get() = dropped.get()

    fun offer(sbn: StatusBarNotification) {
        if (closed.get() || sbn.packageName == ownPackage || sbn.packageName !in packages ||
            sbn.notification.flags and Notification.FLAG_GROUP_SUMMARY != 0
        ) return
        val extras = sbn.notification.extras ?: return
        fun field(key: String) =
            extras.getCharSequence(key)?.toString()?.takeCaptureFragment(1600)?.takeIf(String::isNotBlank)
        val lines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
        val incoming = IncomingNotification(NotificationIdentity(sbn), sbn.packageName,
            field(Notification.EXTRA_TITLE), field(Notification.EXTRA_TEXT), field(Notification.EXTRA_BIG_TEXT),
            lines?.take(6)?.map { it.toString().takeCaptureFragment(500) }.orEmpty(), (lines?.size ?: 0) > 6)
        if (pending.getAndIncrement() >= capacity) {
            pending.decrementAndGet()
            if (closed.get()) return
            val count = dropped.incrementAndGet()
            if (count and (count - 1) == 0L) Log.w("RadarCapture", "Notification queue drops: $count")
        } else if (queue.trySend(incoming).isFailure) {
            pending.decrementAndGet()
        }
    }

    fun remove(sbn: StatusBarNotification) {
        if (sbn.packageName in packages) queue.trySend(NotificationEvent.Removed(NotificationIdentity(sbn)))
    }

    fun backfill(notifications: Array<StatusBarNotification>) {
        reconcile(notifications)
        notifications.forEach(::offer)
    }

    fun reconcile(notifications: Array<StatusBarNotification>) {
        queue.trySend(NotificationEvent.Reconciled(notifications.associate { it.key to it.postTime }))
    }

    suspend fun consume(repository: ExpressRepository, readPrefs: suspend () -> UserPreferences) {
        for (event in queue) {
            try {
                process(dequeued(event), repository, readPrefs, System.currentTimeMillis())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w("RadarCapture", "Notification capture failed (" + failure.javaClass.simpleName + ")")
            }
        }
    }

    internal fun tryTake(): NotificationEvent? = queue.tryReceive().getOrNull()?.let(::dequeued)

    private fun dequeued(event: NotificationEvent): NotificationEvent {
        if (event is IncomingNotification) pending.decrementAndGet()
        return event
    }

    suspend fun process(
        event: NotificationEvent, repository: ExpressRepository, readPrefs: suspend () -> UserPreferences,
        receivedAt: Long
    ): Pair<String, Int>? = when (event) {
        is NotificationEvent.Removed -> { instances.remove(event.identity); null }
        is NotificationEvent.Reconciled -> { instances.reconcile(event.active); null }
        is IncomingNotification -> capture(event, repository, readPrefs, receivedAt)
    }

    private suspend fun capture(
        incoming: IncomingNotification, repository: ExpressRepository, readPrefs: suspend () -> UserPreferences,
        receivedAt: Long
    ): Pair<String, Int>? {
        val prefs = readPrefs()
        if (!prefs.enabled(CaptureSwitch.NOTIFICATIONS)) return null
        val parsed = incoming.parse(prefs.customRules)
        if (parsed.pickups.isEmpty()) return null
        val key = instances.previewKey(incoming.identity)
        val version = incoming.contentVersion()
        val observations = parsed.pickups.map {
            Observation(SourceType.NOTIFICATION, key, it.copy(sourceAppPackage = incoming.packageName),
                incoming.identity.postTime, receivedAt,
                "pickup:" + fingerprintOf(version, it.fingerprint()),
                legacyNotificationFingerprints = { parsed.legacyFingerprints(version, requireNotNull(it.pickupCode)) })
        }
        val count = repository.capture(observations) {
            readPrefs().enabled(CaptureSwitch.NOTIFICATIONS) && instances.post(incoming.identity, key)
        }
        return key to count
    }

    fun close() {
        closed.set(true)
        queue.close()
    }

    fun cancel() {
        closed.set(true)
        queue.cancel()
    }

    companion object {
        private val packages = setOf("com.tencent.mm", "com.xunmeng.pinduoduo", "com.taobao.taobao",
            "com.cainiao.wireless", "com.jingdong.app.mall", "com.jd.jdl.gxj", "com.sf.activity",
            "com.fcbox.hivebox", "com.ss.android.ugc.aweme", "com.android.mms", "com.miui.mms", "com.google.android.apps.messaging",
            IncomingNotification.ALIPAY, "cn.beekee.zhongtong", "com.yunda.app")
    }
}

internal class NotificationInstances(private val store: NotificationSessionStore? = null) {
    private var sessions = store?.load().orEmpty()

    @Synchronized
    fun previewKey(identity: NotificationIdentity): String {
        val previous = sessions[fingerprintOf(identity.key)]
        return instanceKey(identity, previous)
    }

    @Synchronized
    fun post(identity: NotificationIdentity, expectedKey: String): Boolean {
        val key = fingerprintOf(identity.key)
        val time = identity.postTime
        val previous = sessions[key]
        if (instanceKey(identity, previous) != expectedKey) return false
        val active = previous?.active
        val instance = active?.copy(lastSeenPostTime = maxOf(time, active.lastSeenPostTime))
            ?: ActiveNotificationInstance(time, time)
        val session = NotificationSession(previous?.generation ?: 0, instance)
        if (session != previous) persist(sessions + (key to session))
        return true
    }

    private fun instanceKey(identity: NotificationIdentity, session: NotificationSession?): String =
        "${identity.key}:notify:${session?.active?.originPostTime ?: identity.postTime}:${session?.generation ?: 0}"

    @Synchronized
    fun remove(identity: NotificationIdentity) {
        val key = fingerprintOf(identity.key)
        val session = sessions[key] ?: return
        val active = session.active ?: return
        if (identity.postTime >= active.originPostTime) {
            persist(sessions + (key to NotificationSession(session.generation + 1)))
        }
    }

    @Synchronized
    fun reconcile(notifications: Map<String, Long>) {
        val current = notifications.mapKeys { fingerprintOf(it.key) }
        val reconciled = sessions.mapValues { (key, session) ->
            val active = session.active ?: return@mapValues session
            val time = current[key] ?: return@mapValues NotificationSession(session.generation + 1)
            session.copy(active = active.copy(lastSeenPostTime = maxOf(active.lastSeenPostTime, time)))
        }
        if (reconciled != sessions) persist(reconciled)
    }

    private fun persist(next: Map<String, NotificationSession>) {
        // A queued observation can reach Room as soon as post() returns.
        store?.save(next)
        sessions = next
    }
}
