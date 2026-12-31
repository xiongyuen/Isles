package io.isles.files

import android.app.NotificationChannel
import android.app.NotificationManager
import android.Manifest
import android.content.pm.PackageManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.work.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

object SyncSchedule {
    fun scheduleCleanup(context: Context) {
        val request = PeriodicWorkRequestBuilder<TrashCleanupWorker>(1, TimeUnit.DAYS)
            .setInitialDelay(1, TimeUnit.DAYS).build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork("trash/maintenance",
            ExistingPeriodicWorkPolicy.KEEP, request)
    }
    private fun options(plan: SyncPlan) = workDataOf("plan" to plan.id)

    @Volatile var running: String? = null
        internal set

    fun enqueue(context: Context, plan: SyncPlan, manual: Boolean = false) {
        if (plan.paused) return
        val conditions = Constraints.Builder()
            .setRequiresCharging(plan.charging && !manual)
            .build()
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setInputData(workDataOf("plan" to plan.id, "manual" to manual))
            .setConstraints(conditions)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build()
        val name = (if (manual) "manual/" else "run/") + plan.id
        val policy = if (manual) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
        WorkManager.getInstance(context).enqueueUniqueWork(name, policy, request)
    }

    fun stop(context: Context, id: String) {
        val wm = WorkManager.getInstance(context)
        for (key in listOf("run/", "manual/", "period/", "signal/")) wm.cancelUniqueWork(key + id)
    }

    fun configure(context: Context, plan: SyncPlan) {
        stop(context, plan.id)
        if (plan.paused || plan.timing == Timing.MANUAL) return
        val wm = WorkManager.getInstance(context)
        val interval = if (plan.timing == Timing.LIVE) 15L else plan.minutes.toLong()
        val job = PeriodicWorkRequestBuilder<SyncTrigger>(interval, TimeUnit.MINUTES)
            .setInputData(options(plan)).setInitialDelay(interval,TimeUnit.MINUTES).build()
        wm.enqueueUniquePeriodicWork("period/"+plan.id,ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE,job)
        if (plan.timing == Timing.LIVE) watch(context, plan)
    }

    fun watch(context: Context, plan: SyncPlan) {
        val trigger = Constraints.Builder().addContentUriTrigger(MediaStore.Files.getContentUri("external"),true)
            .addContentUriTrigger(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,true)
            .addContentUriTrigger(MediaStore.Video.Media.EXTERNAL_CONTENT_URI,true)
            .setTriggerContentUpdateDelay(8,TimeUnit.SECONDS)
            .setTriggerContentMaxDelay(45,TimeUnit.SECONDS).build()
        val job = OneTimeWorkRequestBuilder<SyncTrigger>().setConstraints(trigger)
            .setInputData(workDataOf("plan" to plan.id, "signal" to true)).build()
        WorkManager.getInstance(context).enqueueUniqueWork("signal/"+plan.id,ExistingWorkPolicy.APPEND_OR_REPLACE,job)
    }
}

class SyncTrigger(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val plan = SyncStore(applicationContext).find(inputData.getString("plan") ?: return Result.success())
            ?: return Result.success()
        if (!plan.paused && plan.timing != Timing.MANUAL) {
            SyncSchedule.enqueue(applicationContext,plan)
            if (inputData.getBoolean("signal",false) && plan.timing == Timing.LIVE)
                SyncSchedule.watch(applicationContext,plan)
        }
        return Result.success()
    }
}

class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val store = SyncStore(context)
    private val wifi = context.getSystemService(ConnectivityManager::class.java)
    private val notifications = context.getSystemService(NotificationManager::class.java)
    private fun connected() = wifi.getNetworkCapabilities(wifi.activeNetwork)
        ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true

    private fun notification(title: String, text: String): ForegroundInfo {
        val channel = "isles-sync"
        notifications.createNotificationChannel(NotificationChannel(channel,"文件同步",NotificationManager.IMPORTANCE_LOW))
        val notification = NotificationCompat.Builder(applicationContext,channel)
            .setContentTitle(title).setContentText(text).setOngoing(true).setOnlyAlertOnce(true)
            .setSmallIcon(android.R.drawable.stat_notify_sync).build()
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(5703, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else ForegroundInfo(5703, notification)
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        serial.withLock {
            SyncSchedule.running = inputData.getString("plan")
            try { runTask() } finally { SyncSchedule.running = null }
        }
    }

    private suspend fun runTask(): Result {
        val key = inputData.getString("plan") ?: return Result.failure()
        val plan = store.find(key) ?: return Result.success()
        if (plan.paused) return Result.success()
        val manual = inputData.getBoolean("manual", false)
        val job = kotlin.coroutines.coroutineContext
        var lastCheck = 0L
        var lastUpdate = 0L
        var lastText = "连接服务器"
        var foreground = false
        val begin = SystemClock.elapsedRealtime()
        var measuring = ""
        var routeUnchanged: () -> Boolean = { true }
        var startedAt = begin
        fun checkState() {
            job.ensureActive()
            if (!routeUnchanged()) throw IOException("组网设置已更改，请重新同步")
            if (isStopped) throw CancellationException()
            val now = SystemClock.elapsedRealtime()
            if (now - lastCheck >= 800 || lastCheck == 0L) {
                lastCheck = now
                if (store.find(key) != plan) throw CancellationException()
                val storageAllowed = if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
                    else applicationContext.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                        PackageManager.PERMISSION_GRANTED
                require(storageAllowed) { "存储权限已关闭，已停止同步，请重新授权" }
                if (plan.wifi && !connected()) throw IOException("等待 Wi-Fi 连接")
            }
        }
        try {
            checkState()
            val root = Environment.getExternalStorageDirectory().canonicalFile
            val local = File(plan.local)
            require(local.canonicalFile == local && local.toPath().startsWith(root.toPath())) { "手机目录已变化" }
            if (manual) {
                try { setForeground(notification(plan.name, lastText)); foreground = true }
                catch (e: IllegalStateException) { /* Continue under the normal WorkManager time budget. */ }
            }
            store.update(key, "正在连接…")
            val login = store.login(plan)
            routeUnchanged = MeshNetwork.watchRoute(login.serverHost())
            val result = login.connect().use { v ->
                val base = if (plan.remote.isEmpty()) v.root else File(v.root, plan.remote)
                require(base.normalize() == base && v.owns(base))
                val engine = SyncEngine(SyncFolder(local),SyncFolder(base,v),plan.mode,store.book(key),::checkState,
                    plan.propagateDeletes,plan.trash) { t ->
                    val now = SystemClock.elapsedRealtime()
                    if (measuring != t.path) {
                        measuring = t.path
                        startedAt = now
                    }
                    if (now - lastUpdate > 750 || lastUpdate == 0L) {
                        lastUpdate = now
                        val details = if (t.size > 0) " · ${bytes(t.done)} / ${bytes(t.size)}" else ""
                        val resume = if (t.offset > 0) " · 从 ${bytes(t.offset)} 继续" else ""
                        val speed = (t.done - t.offset) * 1000 / (now - startedAt).coerceAtLeast(1L)
                        val estimate = if (speed > 0 && now - startedAt > 500 && t.done < t.size)
                            "\n${bytes(speed)}/秒 · 本文件约剩 ${(t.size - t.done) / speed + 1} 秒" else ""
                        lastText = t.note + details + resume + estimate + "\n" + t.path.takeLast(120)
                        store.update(key,lastText,if (t.size > 0) t.done.toFloat() / t.size else -1f)
                        if (foreground || now - begin > 10000) {
                            setForegroundAsync(notification(plan.name,lastText.replace('\n',' ')))
                            foreground = true
                        }
                    }
                }
                engine.run()
            }
            checkState()
            val summary = buildString {
                append("完成 ${result.copied} · 跳过 ${result.skipped} · 传输 ${bytes(result.written)}")
                if (result.keptMissing > 0) append("\n尊重已删除的目标，未补传 ${result.keptMissing} 项")
                if (result.archived > 0) append("\n同步删除 ${result.archived} 项" +
                    (if (plan.trash.enabled) " · 已移入回收站\n" else " · 永久删除\n") +
                    result.archivedPaths.joinToString("\n"))
                result.cleanup?.let { cleanup ->
                    if (cleanup.count > 0) append("\n回收站清理 ${cleanup.count} 项 · ${bytes(cleanup.bytes)}")
                    if (cleanup.failures.isNotEmpty()) append("\n未完成清理 · ${cleanup.failures.first()}")
                }
                if (result.resumed > 0) append(" · 断点已保留 ${bytes(result.resumed)}")
                if (result.whole > 0) append("\nWebDAV 整文件上传 ${result.whole} 项")
                if (result.conflicts > 0) append("\n冲突 ${result.conflicts} 项，双方未覆盖：\n" + result.issues.joinToString("\n"))
            }
            store.update(key,summary,log = manual || result.copied > 0 || result.conflicts > 0 || result.archived > 0 ||
                result.cleanup?.let { it.count > 0 || it.failures.isNotEmpty() } == true)
            return Result.success()
        } catch (e: CancellationException) {
            if (store.find(key) == plan) store.update(key,"已中断，断点保留")
            throw e
        } catch (e: Exception) {
            val retry = runAttemptCount < 3 && e is IOException
            if (store.find(key) == plan) {
                val reason = if (e is java.security.GeneralSecurityException) "无法读取凭据，请重新创建任务"
                    else (e.message ?: e.javaClass.simpleName).take(200)
                store.update(key,(if (retry) "等待重试" else "未完成") + " · " + reason + "\n" + lastText, log = true)
            }
            return if (retry) Result.retry() else Result.failure()
        }
    }

    companion object { internal val serial = Mutex() }
}

// Use the same lock as transfers. Reading the index or restoring a local file
// does not require the server to be online.
internal suspend fun <T> withTaskTrash(context: Context, plan: SyncPlan, action: (SyncTrash) -> T): T =
    withContext(Dispatchers.IO) {
        SyncWorker.serial.withLock {
            val store = SyncStore(context)
            val job = kotlin.coroutines.coroutineContext
            var routeUnchanged: () -> Boolean = { true }
            var remote: NetworkVolume? = null
            val server by lazy {
                if (plan.wifi) {
                    val cm = context.getSystemService(ConnectivityManager::class.java)
                    require(cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
                        "请连接 Wi-Fi 后操作服务器回收站"
                    }
                }
                val login = store.login(plan)
                routeUnchanged = MeshNetwork.watchRoute(login.serverHost())
                val v = login.connect()
                remote = v
                val root = if (plan.remote.isEmpty()) v.root else File(v.root, plan.remote)
                require(root.normalize() == root && v.owns(root))
                SyncFolder(root, v)
            }
            val phone by lazy {
                val base = File(plan.local)
                require(base.toPath().startsWith(Environment.getExternalStorageDirectory().canonicalFile.toPath()))
                SyncFolder(base)
            }
            var lastCheck = 0L
            fun active() {
                job.ensureActive()
                require(routeUnchanged()) { "组网设置已更改，请重新打开回收站" }
                val now = SystemClock.elapsedRealtime()
                if (lastCheck == 0L || now - lastCheck >= 500L) {
                    require(store.find(plan.id) == plan) { "任务已变化，请重新打开" }
                    lastCheck = now
                }
            }
            try {
                active()
                action(SyncTrash(store.book(plan.id), plan.trash, { if (it) phone else server }, ::active,
                    otherClaims = { store.otherTrashIds(plan.id) }))
            } finally { remote?.close() }
        }
    }

class TrashCleanupWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val store = SyncStore(applicationContext)
        for (plan in store.plans()) {
            if (plan.paused) continue
            try {
                val result = withTaskTrash(applicationContext, plan) { it.purge() }
                if (result.count > 0 || result.failures.isNotEmpty()) {
                    val issue = result.failures.firstOrNull()?.let { " · $it" }.orEmpty()
                    store.update(plan.id, "回收站清理 ${result.count} 项 · ${bytes(result.bytes)}$issue", log = true)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                store.update(plan.id, "回收站清理推迟 · ${e.message.orEmpty().take(100)}", log = true)
            }
        }
        return Result.success()
    }
}
