package io.isles.files

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import java.time.LocalTime
import java.time.format.DateTimeFormatter

internal data class MeshReading(
    val status: MeshStatus? = null,
    val time: String = "",
    val warning: String = ""
)

private val clockFormat = DateTimeFormatter.ofPattern("HH:mm:ss")

// Bound to the visible Activity, independent of the current browser screen.
// Cancellation only releases the foreground lease. File sockets and scheduled
// sync still own their sessions, and the worker's idle timeout remains in force.
internal suspend fun maintainForegroundMesh(
    profiles: Flow<MeshConfig?>,
    beat: (MeshConfig) -> Unit = MeshNetwork::keepAlive,
    pause: suspend (Long) -> Unit = { delay(it) }
) {
    profiles.collectLatest { config ->
        if (config?.embedded != true) return@collectLatest
        var retry = 3000L
        while (currentCoroutineContext().isActive) {
            val wait = try {
                beat(config)
                retry = 3000L
                25000L
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                retry.also { retry = (it * 2).coerceAtMost(25000L) }
            }
            pause(wait)
        }
    }
}

// One sequential sampler per visible screen. Read the local route table only,
// without probing remote file services, reconnecting or touching credentials.
internal fun meshReadings(
    read: () -> MeshStatus = MeshNetwork::status,
    nanos: () -> Long = System::nanoTime,
    pause: suspend (Long) -> Unit = { delay(it) }
) = flow {
    var empty = 0
    while (currentCoroutineContext().isActive) {
        val started = nanos()
        val reading = try {
            val now = read()
            empty = if (now.devices.isEmpty()) empty + 1 else 0
            val warning = when {
                empty < 11 -> ""
                now.waitingForPin -> "尚未验证任何入口。请检查节点在线状态、映射协议和公钥是否与服务器一致。"
                else -> "还没发现节点。请核对安全模式和节点入口。访问列表留空不影响发现设备。"
            }
            MeshReading(now,LocalTime.now().format(clockFormat),warning)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            empty = 0
            MeshReading(warning = ((e as? MeshFailure)?.message ?: "读取组网状态失败") + "，稍后自动重试")
        }
        emit(reading)
        val elapsed = (nanos() - started) / 1_000_000L
        pause(if (reading.status == null) 3000L else (1000L - elapsed).coerceAtLeast(150L))
    }
}

// Check again at the start of the batch, independently of the displayed snapshot.
// Do not interrupt a move or retry a write if the overlay reroutes in flight.
internal fun checkDirectStart(ips: Set<String>, read: () -> MeshStatus = MeshNetwork::status) {
    if (ips.isEmpty()) return
    val status = try { read() }
    catch (e: CancellationException) { throw e }
    catch (e: MeshFailure) { throw e }
    catch (_: Exception) { throw MeshFailure("无法确认 EasyTier 直连，未开始传输") }
    val pending = ips.filter { status.route(it)?.direct != true }
    if (pending.isNotEmpty()) throw MeshFailure(pending.joinToString("、") + " 尚未直连，未开始传输。请稍后再点粘贴。")
}
