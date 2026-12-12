package com.vpnautoswitch.module.system

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import com.vpnautoswitch.module.BuildConfig

internal val replayingTargetLaunch = ThreadLocal<Boolean>()
private const val TARGET_VPN_WAIT_MS = 6_000L

internal data class DeferredTargetLaunch(
    val intent: Intent,
    val packageName: String,
    val client: String,
    val ruleId: String,
    val deadline: Long,
)

// 事件入口：把 AMS 回调转成工作线程上的任务，初始化未完成时先排队

internal fun Engine.onForeground(packageName: String) {
    handler.post { dispatchForeground(packageName) }
}

/** 只读已缓存配置，供 Activity 启动 hook 在 system_server 锁内快速判断。 */
internal fun Engine.shouldDeferTargetLaunch(intent: Intent, packageName: String): Boolean {
    if (intent.action != Intent.ACTION_MAIN || !intent.hasCategory(Intent.CATEGORY_LAUNCHER)) return false
    if (intent.component?.packageName != packageName || intent.data != null ||
        intent.selector != null || intent.clipData != null || intent.type != null
    ) return false
    if (context() == null) return false
    val cfg = ConfigRepo.peek() ?: return false
    return cfg.enabled && cfg.launchVpnBeforeTarget && packageName != BuildConfig.APPLICATION_ID &&
        packageName !in cfg.offTargets && packageName !in cfg.knownClients() &&
        (packageName in cfg.targets || cfg.rules.any { it.enabled && packageName in it.targets })
}

/** 捕获应用图标启动请求；实际工作全部在 Engine 线程执行。 */
internal fun Engine.deferTargetLaunch(intent: Intent): Boolean =
    handler.post { beginDeferredTargetLaunch(intent) }

private fun Engine.beginDeferredTargetLaunch(intent: Intent) {
    val ctx = context()
    val pkg = intent.component?.packageName
    if (ctx == null || pkg.isNullOrEmpty()) return
    val raw = ConfigRepo.getOrNull(ctx)
    if (raw == null || !raw.enabled || !raw.launchVpnBeforeTarget || pkg in raw.offTargets ||
        pkg in raw.knownClients()
    ) {
        launchDeferredTarget(ctx, intent)
        return
    }
    val owner = raw.rules.firstOrNull { it.enabled && pkg in it.targets }
    if (owner == null && pkg !in raw.targets) {
        launchDeferredTarget(ctx, intent)
        return
    }
    val cfg = if (owner == null) raw else raw.forClient(owner.vpnPackage, owner.id)
    probeNetwork(ctx)
    refreshWifiSuppression(ctx, raw)
    if (raw.scheduleEnabled) refreshSchedule(ctx, raw)
    // 网络条件不允许自动连接时，按用户原意直接打开目标应用。
    if (cfg.vpnPackage.isEmpty() || wifiSuppressed || !isNetworkAllowed(cfg, pkg) || automationPaused ||
        screenOffActive || (raw.scheduleEnabled && raw.scheduleOffOutside && !scheduleInWindow)
    ) {
        launchDeferredTarget(ctx, intent)
        return
    }
    if (pendingTargetLaunch?.packageName == pkg && pendingTargetLaunch?.client == cfg.vpnPackage) return
    manualClientPackage = null
    deferredFallbackPackage = null
    offAppForeground = null
    if (hasLaunchTunnel(ctx, cfg.vpnPackage)) {
        cancelQueuedVpnActions()
        activePkg = cfg.vpnPackage
        activeRuleId = owner?.id.orEmpty()
        launchDeferredTarget(ctx, intent)
        return
    }

    cancelQueuedVpnActions()
    ClientStartGuard.release()
    val pending = DeferredTargetLaunch(
        intent = intent,
        packageName = pkg,
        client = cfg.vpnPackage,
        ruleId = owner?.id.orEmpty(),
        deadline = SystemClock.elapsedRealtime() + TARGET_VPN_WAIT_MS,
    )
    pendingTargetLaunch = pending
    log(ctx, LogCat.START, "$pkg launch held: starting ${cfg.vpnPackage} silently first")
    if (ExternalControl.startSilently(ctx, cfg.vpnPackage)) {
        pollDeferredTargetLaunch(ctx, pending)
    } else {
        resumeWithoutVpn(ctx, pending, "silent start unavailable")
    }
}

private fun Engine.pollDeferredTargetLaunch(ctx: Context, pending: DeferredTargetLaunch) {
    if (pendingTargetLaunch !== pending) return
    val cfg = ConfigRepo.getOrNull(ctx)
    if (cfg == null || !cfg.enabled || !cfg.launchVpnBeforeTarget || automationPaused ||
        wifiSuppressed || screenOffActive || pending.packageName in cfg.offTargets ||
        offAppForeground != null
    ) {
        resumeWithoutVpn(ctx, pending, "VPN start no longer applies")
        return
    }
    val owner = cfg.rules.firstOrNull { it.enabled && pending.packageName in it.targets }
    val effective = if (owner == null) cfg else cfg.forClient(owner.vpnPackage, owner.id)
    if ((owner == null && pending.packageName !in cfg.targets) || effective.vpnPackage != pending.client ||
        !isNetworkAllowed(effective, pending.packageName)
    ) {
        resumeWithoutVpn(ctx, pending, "VPN rule changed")
        return
    }
    if (hasLaunchTunnel(ctx, pending.client)) {
        activePkg = pending.client
        activeRuleId = pending.ruleId
        log(ctx, LogCat.START, "VPN connected -> resume ${pending.packageName}")
        launchDeferredTarget(ctx, pending.intent)
        return
    }
    if (SystemClock.elapsedRealtime() >= pending.deadline) {
        resumeWithoutVpn(ctx, pending, "VPN wait timed out")
        return
    }
    handler.postDelayed({ pollDeferredTargetLaunch(ctx, pending) }, 300L)
}

private fun Engine.hasLaunchTunnel(ctx: Context, client: String): Boolean = try {
    val cm = ctx.getSystemService(ConnectivityManager::class.java)
    val uid = ctx.packageManager.getApplicationInfo(client, 0).uid
    cm != null && cm.allNetworks.any { network ->
        val caps = cm.getNetworkCapabilities(network) ?: return@any false
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@any false
        val owner = if (android.os.Build.VERSION.SDK_INT >= 29) caps.ownerUid else -1
        if (owner >= 0) owner == uid else activePkg.isEmpty() || activePkg == client
    }
} catch (_: Exception) {
    false
}

private fun Engine.resumeWithoutVpn(ctx: Context, pending: DeferredTargetLaunch, reason: String) {
    deferredFallbackPackage = pending.packageName
    log(ctx, LogCat.START, "$reason -> resume ${pending.packageName} without waiting again")
    launchDeferredTarget(ctx, pending.intent)
}

private fun Engine.launchDeferredTarget(ctx: Context, original: Intent) {
    pendingTargetLaunch = null
    val component = original.component ?: return
    try {
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            .setPackage(component.packageName)
        val valid = ctx.packageManager.queryIntentActivities(launcher, 0).any {
            val info = it.activityInfo
            info.packageName == component.packageName && info.name == component.className &&
                info.exported && info.permission == null
        }
        if (!valid) return
        val intent = launcher.setComponent(component).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED,
        )
        replayingTargetLaunch.set(true)
        ctx.startActivity(intent)
    } catch (t: Throwable) {
        log(ctx, LogCat.START, "resume ${original.component?.packageName} failed: $t")
    } finally {
        replayingTargetLaunch.remove()
    }
}

internal fun Engine.cancelQueuedVpnActions() {
    offToken++
    startToken++
    offGeneration++
    offGuardToken++
    closeChainRunning = false
    closeChainStartedAt = 0L
    offToastPending = false
    pendingGuard = null
    pendingPrewarm = null
    pendingSwitchRuleId = null
    guardUntil = 0L
    markPendingExternalMode(null)
    stopWatchdog()
}

internal fun Engine.isManualClientUse(pkg: String): Boolean =
    pkg == manualClientPackage &&
        (lastForeground == pkg || SystemClock.elapsedRealtime() < manualClientGraceUntil)

internal fun Engine.onClientIconLaunching(pkg: String): Boolean {
    if (ConfigRepo.peek()?.knownClients()?.contains(pkg) != true) return false
    ClientStartGuard.release()
    handler.post {
        manualClientPackage = pkg
        manualClientGraceUntil = SystemClock.elapsedRealtime() + 10_000L
        pendingTargetLaunch = null
        cancelQueuedVpnActions()
        autoSession = false
    }
    return true
}

/**
 * 应用刚开始启动（Activity 还没 resumed）时的探测。
 *
 * activityResumed 要等应用画出第一帧才回调，那时才开始连 VPN，
 * 用户看到的就是「应用已经打开了，网还没通」。这里在 startActivity 阶段先看一眼：
 * 是目标应用、VPN 又没连上，就提前把常驻设置写上，让系统在应用启动的同时 bind VpnService。
 */
internal fun Engine.onAppLaunching(packageName: String) {
    if (packageName.isEmpty()) return
    handler.post {
        // 用户自己点开了 VPN 客户端：他要用它，立刻撤掉强停后的自启抑制，
        // 否则他点「连接」会起不来，看起来像模块把客户端弄坏了
        if (packageName in ConfigRepo.get(context()).knownClients()) ClientStartGuard.release()
        prewarm(packageName)
    }
}

internal fun Engine.prewarm(pkg: String) {
    val ctx = context() ?: return
    val raw = ConfigRepo.getOrNull(ctx)
    if (raw == null) {
        noteConfigMissing(ctx, pkg)
        return
    }
    // 这个应用属于哪个组：命中组就用组的客户端和目标表，否则按默认组
    val owner = raw.rules.firstOrNull { it.enabled && pkg in it.targets }
    if (owner == null && !raw.targets.contains(pkg)) return
    val cfg = if (owner == null) raw else raw.forClient(owner.vpnPackage, owner.id)
    if (!cfg.enabled || !cfg.hasAnyClient()) return
    if (pkg == cfg.vpnPackage || pkg == BuildConfig.APPLICATION_ID) return
    // 开机早期注册的网络回调可能一直没来，这里按当下网络补一次判断：
    // 否则 lastTransport 是 0、wifiSuppressed 还是初始的 false，Wi-Fi 规则等于没配。
    probeNetwork(ctx)
    refreshWifiSuppression(ctx, raw)
    // 手动关闭只压住被关的那一组：prewarm 的是另一组的应用就照常探
    val offBlocked = userOff && (userOffRule == null || userOffRule == owner?.id.orEmpty())
    if (automationPaused || offBlocked || wifiSuppressed || offAppForeground != null) return
    if (screenOffActive) return
    if (!isNetworkAllowed(cfg, pkg)) return
    // 已经连着就不用插手，resumed 之后走正常流程
    if (hasVpnTransport(ctx)) return

    // 同一次启动会连着走好几次 startActivity，同一个包只提前探一次
    val now = SystemClock.elapsedRealtime()
    if (pkg == lastPrewarmPkg && now - lastPrewarmAt < PREWARM_DEDUPE_MS) return
    lastPrewarmPkg = pkg
    lastPrewarmAt = now

    log(ctx, LogCat.DIAG, "$pkg launching -> prewarm")
    ensureVpn(ctx, cfg, pkg, owner)
    // 点了又立刻退出时没人收尾，交给看门狗发现「没有目标存活」后再关
    startWatchdog()
}

/**
 * @param detail 触发这次回调的 AMS 方法与进程 pid，只写进日志，用来区分
 *   「真的退出了」和「AMS 清理残留记录」。null 表示调用方没提供。
 */
internal fun Engine.onProcessDied(packageName: String, detail: String? = null) {
    handler.post { dispatchProcessDied(packageName, detail) }
}

internal fun Engine.onTaskRemoved(packageName: String) {
    handler.post { dispatchTaskRemoved(packageName) }
}

internal fun Engine.dispatchForeground(packageName: String) {
    if (!booted) {
        enqueue(Engine.PendingEvent.Foreground(packageName))
        return
    }
    handleForeground(packageName)
    publishRuntime(context())
}

internal fun Engine.dispatchProcessDied(packageName: String, detail: String? = null) {
    if (!booted) {
        enqueue(Engine.PendingEvent.Died(packageName, detail))
        return
    }
    handleProcessDied(packageName, detail)
    publishRuntime(context())
}

internal fun Engine.dispatchTaskRemoved(packageName: String) {
    if (!booted) {
        enqueue(Engine.PendingEvent.TaskRemoved(packageName))
        return
    }
    handleTaskRemoved(packageName)
    publishRuntime(context())
}

internal fun Engine.enqueue(event: Engine.PendingEvent) {
    if (pendingEvents.size >= MAX_PENDING_EVENTS) pendingEvents.removeFirst()
    pendingEvents.addLast(event)
}

internal fun Engine.replayPendingEvents() {
    while (pendingEvents.isNotEmpty()) {
        when (val event = pendingEvents.removeFirst()) {
            is Engine.PendingEvent.Foreground -> handleForeground(event.packageName)
            is Engine.PendingEvent.Died -> handleProcessDied(event.packageName, event.detail)
            is Engine.PendingEvent.TaskRemoved -> handleTaskRemoved(event.packageName)
        }
    }
}
