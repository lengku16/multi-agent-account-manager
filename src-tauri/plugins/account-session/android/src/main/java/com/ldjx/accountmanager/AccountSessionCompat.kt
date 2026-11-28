package com.ldjx.accountmanager

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import androidx.webkit.WebViewFeature

/**
 * Huawei/厂商 WebView 兼容层的跨进程通信设施。
 *
 * 背景部分设备（如华为自研 WebView）未实现 androidx.webkit MULTI_PROFILE，
 * 无法按原方案为每个账号建立独立 Profile。此时降级为「每会话独立进程 +
 * setDataDirectorySuffix 数据目录隔离」，本文件提供两种模式之间共享的消息协议。
 *
 * 协议（Messenger 双向通道）：
 * - 会话进程 → 主进程：MSG_SESSION_ATTACHED / SESSION_FAILED / PAGE_COMMIT_VISIBLE /
 *   EXTERNAL_AUTH_UNAVAILABLE / IDENTITY_DETECTED / SESSION_LOGGED_OUT / ACTIVITY_CLOSED
 * - 主进程 → 会话进程：MSG_CMD_REVEAL / MSG_CMD_CLOSE
 */
/**
 * 兼容层诊断输出：华为固件的日志隐私管控会过滤第三方应用的 Log API 输出，
 * 但 stderr（logcat tag=RustStdoutStderr）通道不受影响，故双通道输出。
 */
internal fun maamDiag(msg: String) {
    println("[MaamCompat] $msg")
    android.util.Log.i("MaamCompat", msg)
}

object AccountSessionCompat {
    /** 会话进程是否可用降级模式（进程数据目录隔离，API 28+ 支持 suffix）。 */
    val processIsolationAvailable: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            !WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)

    /** 与 MULTI_PROFILE 原生模式一致的能力标志，供 Rust 端合并判断。 */
    fun isMultiProfileSupported(): Boolean =
        WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)

    // ===== Activity → 主进程 =====
    const val MSG_SESSION_ATTACHED = 1
    const val MSG_SESSION_FAILED = 2
    const val MSG_PAGE_COMMIT_VISIBLE = 3
    const val MSG_EXTERNAL_AUTH_UNAVAILABLE = 4
    const val MSG_IDENTITY_DETECTED = 5
    const val MSG_SESSION_LOGGED_OUT = 6
    const val MSG_ACTIVITY_CLOSED = 7

    // ===== 主进程 → Activity =====
    const val MSG_CMD_REVEAL = 101
    const val MSG_CMD_CLOSE = 102

    const val EXTRA_FALLBACK_MODE = "maam.fallbackMode"
    const val EXTRA_HOST_MESSENGER = "maam.hostMessenger"
    const val EXTRA_PENDING_COOKIES = "maam.pendingCookies"

    // AndroidAccountSessionSpec 各字段在 Intent extras 中的键。
    const val EXTRA_SPEC_PROVIDER_ID = "maam.spec.providerId"
    const val EXTRA_SPEC_PROVIDER_NAME = "maam.spec.providerName"
    const val EXTRA_SPEC_UUID = "maam.spec.uuid"
    const val EXTRA_SPEC_ALIAS = "maam.spec.alias"
    const val EXTRA_SPEC_AUTO_ALIAS = "maam.spec.autoAlias"
    const val EXTRA_SPEC_ENTRY_URL = "maam.spec.entryUrl"
    const val EXTRA_SPEC_ALLOWED_HOSTS = "maam.spec.allowedHosts"
    const val EXTRA_SPEC_TIMEZONE = "maam.spec.timezone"
    const val EXTRA_SPEC_TIMEZONE_INIT_SCRIPT = "maam.spec.timezoneInitScript"
    const val EXTRA_SPEC_SWITCH_SEQ = "maam.spec.switchSeq"
    const val EXTRA_SPEC_VIEW_INSTANCE_ID = "maam.spec.viewInstanceId"
    const val EXTRA_SPEC_IS_COLD_START = "maam.spec.isColdStart"

    /** 会话进程的数据目录后缀。uuid 含连字符，suffix 仅允许字母数字下划线，需先剔除。 */
    fun dataDirSuffix(uuid: String): String = "acct_${uuid.replace("-", "")}"

    fun putSpec(intent: Intent, spec: AndroidAccountSessionSpec) {
        intent.putExtra(EXTRA_SPEC_PROVIDER_ID, spec.providerId)
        intent.putExtra(EXTRA_SPEC_PROVIDER_NAME, spec.providerName)
        intent.putExtra(EXTRA_SPEC_UUID, spec.uuid)
        intent.putExtra(EXTRA_SPEC_ALIAS, spec.alias)
        intent.putExtra(EXTRA_SPEC_AUTO_ALIAS, spec.autoAlias)
        intent.putExtra(EXTRA_SPEC_ENTRY_URL, spec.entryUrl)
        intent.putExtra(EXTRA_SPEC_ALLOWED_HOSTS, spec.allowedHosts.toTypedArray())
        spec.timezone?.let { intent.putExtra(EXTRA_SPEC_TIMEZONE, it) }
        spec.timezoneInitScript?.let { intent.putExtra(EXTRA_SPEC_TIMEZONE_INIT_SCRIPT, it) }
        intent.putExtra(EXTRA_SPEC_SWITCH_SEQ, spec.switchSeq)
        intent.putExtra(EXTRA_SPEC_VIEW_INSTANCE_ID, spec.viewInstanceId)
        intent.putExtra(EXTRA_SPEC_IS_COLD_START, spec.isColdStart)
    }

    fun readSpec(intent: Intent): AndroidAccountSessionSpec? {
        val providerId = intent.getStringExtra(EXTRA_SPEC_PROVIDER_ID) ?: return null
        val uuid = intent.getStringExtra(EXTRA_SPEC_UUID) ?: return null
        return AndroidAccountSessionSpec(
            providerId = providerId,
            providerName = intent.getStringExtra(EXTRA_SPEC_PROVIDER_NAME) ?: "",
            uuid = uuid,
            alias = intent.getStringExtra(EXTRA_SPEC_ALIAS) ?: "",
            autoAlias = intent.getBooleanExtra(EXTRA_SPEC_AUTO_ALIAS, false),
            entryUrl = intent.getStringExtra(EXTRA_SPEC_ENTRY_URL) ?: "",
            allowedHosts = intent.getStringArrayExtra(EXTRA_SPEC_ALLOWED_HOSTS)?.toList()
                ?: emptyList(),
            timezone = intent.getStringExtra(EXTRA_SPEC_TIMEZONE),
            timezoneInitScript = intent.getStringExtra(EXTRA_SPEC_TIMEZONE_INIT_SCRIPT),
            switchSeq = intent.getLongExtra(EXTRA_SPEC_SWITCH_SEQ, 0L),
            viewInstanceId = intent.getLongExtra(EXTRA_SPEC_VIEW_INSTANCE_ID, 0L),
            isColdStart = intent.getBooleanExtra(EXTRA_SPEC_IS_COLD_START, false),
        )
    }
}

/** 会话 Activity 内向主进程上报事件的轻量封装；Messenger 未就绪时静默丢弃。 */
internal class SessionEventReporter(private val host: Messenger?) {
    private fun send(what: Int, data: (Bundle) -> Unit) {
        val messenger = host
        if (messenger == null) {
            maamDiag("reporter send($what) skipped: host messenger is null")
            return
        }
        val msg = Message.obtain(null, what)
        data(msg.data)
        runCatching { messenger.send(msg) }
            .onSuccess { maamDiag("reporter sent event what=$what") }
            .onFailure {
                maamDiag("reporter send($what) failed: ${it.message}")
                msg.recycle()
            }
    }

    fun sessionAttached(activityMessenger: Messenger, switchSeq: Long, viewInstanceId: Long) {
        val messenger = host
        if (messenger == null) {
            maamDiag("sessionAttached skipped: host messenger is null")
            return
        }
        val msg = Message.obtain(null, AccountSessionCompat.MSG_SESSION_ATTACHED)
        msg.replyTo = activityMessenger
        msg.data.putLong("switchSeq", switchSeq)
        msg.data.putLong("viewInstanceId", viewInstanceId)
        runCatching { messenger.send(msg) }
            .onSuccess { maamDiag("sessionAttached sent (replyTo registered)") }
            .onFailure {
                maamDiag("sessionAttached failed: ${it.message}")
                msg.recycle()
            }
    }

    fun sessionFailed(switchSeq: Long, viewInstanceId: Long, reason: String) {
        send(AccountSessionCompat.MSG_SESSION_FAILED) {
            it.putLong("switchSeq", switchSeq)
            it.putLong("viewInstanceId", viewInstanceId)
            it.putString("reason", reason)
        }
    }

    fun pageCommitVisible(spec: AndroidAccountSessionSpec, url: String) {
        send(AccountSessionCompat.MSG_PAGE_COMMIT_VISIBLE) {
            it.putString("providerId", spec.providerId)
            it.putString("uuid", spec.uuid)
            it.putLong("switchSeq", spec.switchSeq)
            it.putLong("viewInstanceId", spec.viewInstanceId)
            it.putString("url", url)
        }
    }

    fun externalAuthUnavailable(switchSeq: Long, viewInstanceId: Long, reason: String) {
        send(AccountSessionCompat.MSG_EXTERNAL_AUTH_UNAVAILABLE) {
            it.putLong("switchSeq", switchSeq)
            it.putLong("viewInstanceId", viewInstanceId)
            it.putString("reason", reason)
        }
    }

    fun identityDetected(
        spec: AndroidAccountSessionSpec,
        identity: String,
        avatarUrl: String?,
        quotaText: String?,
        quotaPercent: Int?,
        quotaDetailJson: String?,
    ) {
        send(AccountSessionCompat.MSG_IDENTITY_DETECTED) {
            it.putString("providerId", spec.providerId)
            it.putString("uuid", spec.uuid)
            it.putLong("switchSeq", spec.switchSeq)
            it.putLong("viewInstanceId", spec.viewInstanceId)
            it.putString("identity", identity)
            if (!avatarUrl.isNullOrEmpty()) it.putString("avatarUrl", avatarUrl)
            if (!quotaText.isNullOrEmpty()) it.putString("quotaText", quotaText)
            if (quotaPercent != null) it.putInt("quotaPercent", quotaPercent)
            if (!quotaDetailJson.isNullOrEmpty()) it.putString("quotaDetailJson", quotaDetailJson)
        }
    }

    fun sessionLoggedOut(spec: AndroidAccountSessionSpec) {
        send(AccountSessionCompat.MSG_SESSION_LOGGED_OUT) {
            it.putString("providerId", spec.providerId)
            it.putString("uuid", spec.uuid)
            it.putLong("switchSeq", spec.switchSeq)
            it.putLong("viewInstanceId", spec.viewInstanceId)
        }
    }

    fun activityClosed(switchSeq: Long, viewInstanceId: Long) {
        send(AccountSessionCompat.MSG_ACTIVITY_CLOSED) {
            it.putLong("switchSeq", switchSeq)
            it.putLong("viewInstanceId", viewInstanceId)
        }
    }
}

/**
 * 主进程侧消息中枢：接收会话进程上报，转换为 Coordinator 的既有事件流，
 * 并保存会话侧 Messenger 供下行命令使用。
 */
internal class SessionHostHandler(
    private val onActivityMessenger: (Messenger?) -> Unit,
) : Handler(Looper.getMainLooper()) {
    override fun handleMessage(msg: Message) {
        val data = msg.data ?: return
        maamDiag("${this::class.simpleName} received what=${msg.what}")
        when (msg.what) {
            AccountSessionCompat.MSG_SESSION_ATTACHED -> {
                onActivityMessenger(msg.replyTo)
            }
            AccountSessionCompat.MSG_SESSION_FAILED -> {
                AccountSessionCoordinator.emitSessionFailed(
                    data.getLong("switchSeq"),
                    data.getLong("viewInstanceId"),
                    data.getString("reason") ?: "",
                )
            }
            AccountSessionCompat.MSG_PAGE_COMMIT_VISIBLE -> {
                val spec = AccountSessionCoordinator.currentActiveSpec() ?: return
                if (spec.switchSeq != data.getLong("switchSeq") ||
                    spec.viewInstanceId != data.getLong("viewInstanceId")
                ) {
                    return
                }
                AccountSessionCoordinator.emitPageCommitVisible(spec, data.getString("url") ?: "")
            }
            AccountSessionCompat.MSG_EXTERNAL_AUTH_UNAVAILABLE -> {
                AccountSessionCoordinator.emitExternalAuthUnavailable(
                    data.getLong("switchSeq"),
                    data.getLong("viewInstanceId"),
                    data.getString("reason") ?: "",
                )
            }
            AccountSessionCompat.MSG_IDENTITY_DETECTED -> {
                val spec = AccountSessionCoordinator.currentActiveSpec() ?: return
                if (spec.switchSeq != data.getLong("switchSeq") ||
                    spec.viewInstanceId != data.getLong("viewInstanceId")
                ) {
                    return
                }
                val pct = if (data.containsKey("quotaPercent")) data.getInt("quotaPercent") else null
                AccountSessionCoordinator.emitIdentityDetected(
                    spec,
                    data.getString("identity") ?: "",
                    data.getString("avatarUrl"),
                    data.getString("quotaText"),
                    pct,
                    data.getString("quotaDetailJson"),
                )
            }
            AccountSessionCompat.MSG_SESSION_LOGGED_OUT -> {
                val spec = AccountSessionCoordinator.currentActiveSpec() ?: return
                if (spec.switchSeq != data.getLong("switchSeq") ||
                    spec.viewInstanceId != data.getLong("viewInstanceId")
                ) {
                    return
                }
                AccountSessionCoordinator.emitSessionLoggedOut(spec)
            }
            AccountSessionCompat.MSG_ACTIVITY_CLOSED -> {
                AccountSessionCoordinator.emitActivityClosed(
                    data.getLong("switchSeq"),
                    data.getLong("viewInstanceId"),
                )
            }
        }
    }
}

/** 会话 Activity 侧的下行命令接收器。 */
internal class SessionCommandRouter(
    private val onReveal: (switchSeq: Long, viewInstanceId: Long, title: String) -> Unit,
    private val onClose: () -> Unit,
) : Handler(Looper.getMainLooper()) {
    override fun handleMessage(msg: Message) {
        val data = msg.data ?: return
        maamDiag("${this::class.simpleName} received what=${msg.what}")
        when (msg.what) {
            AccountSessionCompat.MSG_CMD_REVEAL -> onReveal(
                data.getLong("switchSeq"),
                data.getLong("viewInstanceId"),
                data.getString("title") ?: "",
            )
            AccountSessionCompat.MSG_CMD_CLOSE -> onClose()
        }
    }
}
