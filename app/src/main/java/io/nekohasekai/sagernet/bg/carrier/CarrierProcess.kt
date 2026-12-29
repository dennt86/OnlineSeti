package app.qthrone.mobile.bg.carrier

import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

internal class CarrierStartupTimeout(val kind: CarrierKind, vkCallRequestFailed: Boolean = false, reset: Boolean = false,
                                     val repeatedVkReset: Boolean = false, teamsTimeout: Boolean = false,
                                     val repeatedTeamsTimeout: Boolean = false,
                                     val teamsStep: TeamsRequestStep? = null) :
    IllegalStateException(if (teamsTimeout && kind in listOf(CarrierKind.MRTT, CarrierKind.WDTTPLUS))
        (teamsStep?.let { "VK Teams не ответил при ${it.description}." } ?: "VK Teams не ответил вовремя.") +
            " Повторите подключение или выберите другой сервер."
    else if (kind == CarrierKind.MRTT && reset)
        "MRTT не подключился. Соединение с VK было сброшено. Попробуйте другую сеть."
    else if (kind == CarrierKind.MRTT && vkCallRequestFailed)
        "MRTT не подключился. Не удалось связаться с VK Звонками. Проверьте подключение к сети."
    else "Transport client startup timed out")

enum class CarrierKind(val executable: String, val configFlag: String, val minimumApi: Int) {
    QWDTT("libqwdtt.so", "-config", 24),
    MRTT("libmrtt.so", "-config", 26),
    CSQTT("libqwdtt.so", "-csqtt-config", 26),
    OPENFLUX("libopenflux.so", "--qthrone-config", 24),
    OLCRTC("libolcrtc.so", "--qthrone-config", 24),
    DNSTT("libdnstun.so", "--qthrone-config", 24),
    VAYDNS("libdnstun.so", "--qthrone-config", 24),
    SLIPSTREAM("libdnstun.so", "--qthrone-config", 24),
    MASTERDNS("libmasterdns.so", "--qthrone-config", 24),
    S3BYPASS("libs3bypass.so", "--qthrone-config", 24),
    // WDTT Plus takes flags and its secrets as START_CONFIG on stdin, as its own app starts it.
    WDTTPLUS("libwdttplus.so", "", 24),
}

/** These clients report worker/statistics health that the service watchdog can use safely. */
internal val CarrierKind.supportsServiceWatchdog: Boolean
    get() = this == CarrierKind.QWDTT || this == CarrierKind.WDTTPLUS || this == CarrierKind.MRTT

/** Per-launch credentials, deliberately without a generated toString() containing secrets. */
class CarrierBridgeCredentials(val username: String, val password: String) {
    init {
        require(username.toByteArray(Charsets.UTF_8).size in 1..255)
        require(password.toByteArray(Charsets.UTF_8).size in 1..255)
    }
    companion object {
        fun fresh() = CarrierBridgeCredentials(UUID.randomUUID().toString(), UUID.randomUUID().toString())
    }
}

/** Native client owner. Config secrets are removed before provider output enters application logs. */
class CarrierProcess private constructor(private val process: Process, private val config: File, allowInteractions: Boolean, private val kind: CarrierKind,
    private val onStatus: (NativeConnectionStage) -> Unit) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val startupFailure = java.util.concurrent.atomic.AtomicReference<String?>(null)
    private val unavailableCall = AtomicBoolean(false)
    private class UnavailableCall:IllegalStateException("VK: выбранный хеш недоступен; звонок не найден")
    private class TransientStartup:IllegalStateException("Временная ошибка авторизации VK; повторите подключение")
    private val captcha=CarrierCaptchaBridge(process,allowUi=allowInteractions,client=when(kind) { CarrierKind.CSQTT,CarrierKind.MRTT -> "csqtt"; CarrierKind.WDTTPLUS -> "wdttplus"; else -> "qwdtt" })
    private val health=NativeTransportHealth()
    suspend fun awaitWorkers(minimum:Int) {
        if(kind!=CarrierKind.WDTTPLUS || minimum<=0 || health.hasAtLeastWorkers(minimum)) return
        val deadline=System.nanoTime()+10_000_000_000L
        moe.matsuri.nb4a.utils.CoreLog.write(
            "[Info] [WDTTPLUS] Waiting for the first $minimum workers before starting auto-selector probes",
        )
        while(System.nanoTime()<deadline) {
            if(closed.get() || health.hasAtLeastWorkers(minimum)) break
            kotlinx.coroutines.delay(250)
        }
        if(!health.hasAtLeastWorkers(minimum)) {
            moe.matsuri.nb4a.utils.CoreLog.write(
                "[Warning] [WDTTPLUS] Startup worker warm-up timed out; continuing with the available tunnel",
            )
        } else {
            moe.matsuri.nb4a.utils.CoreLog.write(
                "[Info] [WDTTPLUS] First worker group is ready; starting auto-selector probes",
            )
        }
    }
    fun networkRecovered() {
        if (kind != CarrierKind.WDTTPLUS || closed.get()) return
        runCatching {
            synchronized(process) {
                process.outputStream.write("CONNECTION_RECOVERED\n".toByteArray())
                process.outputStream.flush()
            }
        }.onFailure { moe.matsuri.nb4a.utils.CoreLog.write("[Warning] WDTT recovery signal failed") }
    }

    fun recoveryFailure(): Pair<String,Boolean>? {
        if(closed.get() || captcha.waiting) return null
        if(captcha.userCancelled) return "Подтверждение VK отменено" to true
        startupFailure.get()?.let { return it to true }
        if(health.wrongPassword(false)) return WRONG_PASSWORD to true
        val exited=try { process.exitValue();true } catch(_:IllegalThreadStateException) { false }
        return if(exited || health.needsRestart(false,false)) "Транспорт потерял соединение" to false else null
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        captcha.close()
        runCatching { process.outputStream.write("STOP\n".toByteArray()); process.outputStream.flush() }
        runCatching { process.outputStream.close() }
        // Let the Go wrapper shut down its Rust child before sending SIGTERM.
        val deadline=System.nanoTime()+1_000_000_000L
        var exited=false
        while(System.nanoTime()<deadline) {
            exited=try { process.exitValue();true } catch(_:IllegalThreadStateException) { false }
            if(exited) break
            try { Thread.sleep(20) } catch(_:InterruptedException) { Thread.currentThread().interrupt();break }
        }
        if(!exited) {
            runCatching { process.destroy() }
            val terminated=runCatching { CarrierProcessCompat.waitFor(process,1,java.util.concurrent.TimeUnit.SECONDS) }.getOrDefault(false)
            if(!terminated) {
                runCatching { CarrierProcessCompat.destroyForcibly(process) }
                runCatching { CarrierProcessCompat.waitFor(process,1,java.util.concurrent.TimeUnit.SECONDS) }
            }
        }
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
        config.parentFile?.deleteRecursively()
    }

    companion object {
        private const val WRONG_PASSWORD="WDTT Plus: сервер не ответил на рукопожатие WRAP. Проверьте пароль подключения и доступность сервера"

        suspend fun start(
            kind: CarrierKind, nativeDirectory: File, privateDirectory: File,
            apiLevel: Int, privateJson: String, socksPort: Int,
            bridgeCredentials: CarrierBridgeCredentials,
            timeoutMs: Long = 60_000,
            allowInteractions: Boolean = true,
            onStatus: (NativeConnectionStage) -> Unit = {},
            launch: (ProcessBuilder) -> Process = { it.start() },
        ): CarrierProcess {
            val hashes=app.qthrone.mobile.outbound.json.JsonInput.parseObject(privateJson).array("hashes").size
            val attempts=if(kind==CarrierKind.QWDTT) hashes.coerceIn(1,4) else 1
            val deadline=System.nanoTime()+NativeSessionPolicy.startupTimeoutMs(kind,timeoutMs)*1_000_000
            var attempt=0
            var retries=0
            while(attempt<attempts) {
                coroutineContext.ensureActive()
                val remaining=(deadline-System.nanoTime())/1_000_000
                if (remaining <= 0) throw CarrierStartupTimeout(kind)
                try {
                    var launchJson=NativeSessionPolicy.rotatedHashes(privateJson,attempt)
                    // Every launch is a new epoch on the server, as in the original app; a retry included.
                    if(kind==CarrierKind.CSQTT) launchJson=CsqttEpoch.apply(launchJson,CsqttEpoch.reserve(),CsqttEpoch.salt())
                    return startOnce(kind,nativeDirectory,privateDirectory,apiLevel,
                        launchJson,socksPort,bridgeCredentials,
                        remaining,allowInteractions,onStatus,launch,renewStalledSession = retries == 0 && kind == CarrierKind.WDTTPLUS)
                } catch(error:UnavailableCall) {
                    if(attempt==attempts-1) throw error
                    attempt++
                    runCatching { onStatus(NativeConnectionStage.RECONNECTING) }
                    moe.matsuri.nb4a.utils.CoreLog.write("[Info] [QWDTT] VK call unavailable; trying another configured hash")
                } catch(error:TransientStartup) {
                    if(retries>=2) throw error
                    retries++
                    runCatching { onStatus(NativeConnectionStage.RECONNECTING) }
                    moe.matsuri.nb4a.utils.CoreLog.write("[Info] [${kind.name}] Retrying transient transport startup ($retries/2)")
                    delay(retries*2_000L)
                }
            }
            error("No transport candidate")
        }

        private suspend fun startOnce(
            kind: CarrierKind, nativeDirectory: File, privateDirectory: File,
            apiLevel: Int, privateJson: String, socksPort: Int,
            bridgeCredentials: CarrierBridgeCredentials,
            timeoutMs: Long = 60_000,
            allowInteractions: Boolean = true,
            onStatus: (NativeConnectionStage) -> Unit,
            launch: (ProcessBuilder) -> Process = { it.start() },
            renewStalledSession: Boolean,
        ): CarrierProcess {
            // withContext may discard a successful return when cancellation wins the
            // dispatcher hand-off. Keep ownership outside it so that process is closed too.
            var owner: CarrierProcess? = null
            try {
                return withContext(Dispatchers.IO) {
                    require(apiLevel >= kind.minimumApi) { "Transport requires Android API ${kind.minimumApi}" }
                    require(socksPort in 1..65535 && timeoutMs > 0)
                    require(privateJson.toByteArray(Charsets.UTF_8).size <= 65_536) { "Transport configuration is too large" }
                    val executable = File(nativeDirectory, kind.executable)
                    check(executable.isFile && executable.canExecute()) { "Transport client is not installed" }
                    if (kind == CarrierKind.CSQTT) {
                        check(File(nativeDirectory, "libcsqtt_transport.so").canExecute()) { "CSQTT transport client is not installed" }
                    }
                    if (kind == CarrierKind.SLIPSTREAM) {
                        check(File(nativeDirectory, "libslipstream.so").canExecute()) { "Slipstream transport client is not installed" }
                    }
                    check(privateDirectory.isDirectory || privateDirectory.mkdirs()) { "Private transport directory unavailable" }
                    val sessionDirectory=File(privateDirectory,"session-"+UUID.randomUUID().toString())
                    check(sessionDirectory.mkdir()) { "Cannot create private transport session" }
                    val config=File(sessionDirectory,"config.json")
                    check(config.createNewFile()) { "Cannot create private transport configuration" }
                    try {
                        val ownerOnly = config.setReadable(false, false) && config.setWritable(false, false)
                            && config.setReadable(true, true) && config.setWritable(true, true)
                        // Android/Linux support POSIX owner-only modes. JVM unit tests also run on
                        // Windows, where File.setReadable/setWritable cannot express POSIX modes;
                        // there the config inherits the ACL of the app-private/session directory.
                        check(ownerOnly || System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)) {
                            "Cannot protect transport configuration"
                        }
                        config.writeText(privateJson, Charsets.UTF_8)
                        val launchConfig = if (kind == CarrierKind.WDTTPLUS) org.json.JSONObject(privateJson) else null
                        val command = if (launchConfig != null) {
                            val args = launchConfig.getJSONArray("args")
                            listOf(executable.absolutePath) + (0 until args.length()).map {
                                args.getString(it) ?: error("Invalid transport argument")
                            }
                        } else listOf(executable.absolutePath, kind.configFlag, config.absolutePath)
                        val builder = ProcessBuilder(command)
                            .directory(if (launchConfig != null) sessionDirectory else nativeDirectory).redirectErrorStream(true)
                        if (launchConfig != null) builder.environment()["LD_LIBRARY_PATH"] = nativeDirectory.absolutePath
                        builder.environment()["XDG_CACHE_HOME"] = privateDirectory.absolutePath
                        // Keep native scratch files private to this session.
                        if (kind == CarrierKind.MRTT) {
                            builder.environment()["MRTT_DIAGNOSTICS"]="1"
                            builder.environment()["TMPDIR"]=sessionDirectory.absolutePath
                        }
                        if (kind == CarrierKind.CSQTT) {
                            builder.environment()["RAYON_NUM_THREADS"] = "2"
                            // Lifecycle events (stream count, panel restarts) for the watchdog; no addresses or hashes.
                            builder.environment()["CSQTT_DIAGNOSTICS"] = "1"
                        }
                        val child = try { launch(builder) } catch (_: Exception) {
                            throw IllegalStateException("Cannot start transport client")
                        }
                        val running = CarrierProcess(child, config,allowInteractions,kind,onStatus)
                        owner = running
                        if (launchConfig != null) {
                            if ("-vk-teams=true" in command) {
                                val directory = File(app.qthrone.mobile.ktx.app.noBackupFilesDir, "wdttplus/teams")
                                check(directory.isDirectory || directory.mkdirs())
                                val secrets = launchConfig.getJSONObject("start")
                                val identity = listOf(command[command.indexOf("-peer")+1],
                                    command[command.indexOf("-device-id")+1], secrets.getString("connection_password")).joinToString("\u0000")
                                fun digest(label: String) = java.security.MessageDigest.getInstance("SHA-256")
                                    .digest("teams/$label\u0000$identity".toByteArray())
                                val id = digest("id").take(16).joinToString("") { "%02x".format(it.toInt() and 255) }
                                secrets.put("teams_store", File(directory,"$id.enc").absolutePath)
                                secrets.put("teams_key", android.util.Base64.encodeToString(digest("key"),
                                    android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING))
                            }
                            val start = android.util.Base64.encodeToString(launchConfig.getJSONObject("start").toString().toByteArray(Charsets.UTF_8),
                                android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP)
                            val line = "START_CONFIG|" + start + '\n'
                            synchronized(child) { child.outputStream.write(line.toByteArray(Charsets.UTF_8)); child.outputStream.flush() }
                        }
                        runCatching { onStatus(NativeConnectionStage.AUTHORIZING) }
                        val redactor = CarrierLogRedactor(privateJson, bridgeCredentials)
                        moe.matsuri.nb4a.utils.CoreLog.write("[Info] [${kind.name}] Starting native transport")
                        val mobileCarrier = kind == CarrierKind.WDTTPLUS || kind == CarrierKind.MRTT
                        val interruptedStartup = AtomicBoolean(false)
                        val vkCallRequestFailed = AtomicBoolean(false)
                        val teamsAttempts = TeamsStartupAttempts()
                        val vkReset = AtomicBoolean(false)
                        val vkAttempts = VkStartupAttempts()
                        fun checkStartupFailure() {
                            running.startupFailure.get()?.let {
                                if (interruptedStartup.get()) throw TransientStartup()
                                throw IllegalStateException(it)
                            }
                        }
                        val outputReader=Thread({ runCatching { child.inputStream.bufferedReader().use { input ->
                            input.forEachLine { line ->
                                if (kind == CarrierKind.MRTT) vkAttempts.observe(line)
                                teamsAttempts.observe(line)
                                if (kind == CarrierKind.MRTT && line.contains("Calls messages.getCallToken: request failed")) {
                                    vkCallRequestFailed.set(true)
                                    vkReset.set(line.contains("request failed [reset]"))
                                }
                                runCatching { onStatus(running.health.accept(line)) }
                                running.captcha.accept(line)
                                if(NativeSessionPolicy.unavailableCall(line)) running.unavailableCall.set(true)
                                NativeSessionPolicy.startupFailure(line)?.let {
                                    if (running.startupFailure.get() == null) {
                                        interruptedStartup.set(mobileCarrier && NativeTransportHealth.isRouteError(line))
                                        running.startupFailure.set(it)
                                    }
                                }
                                redactor.redact(line)?.let { safe -> moe.matsuri.nb4a.utils.CoreLog.write("[Info] [${kind.name}] $safe") }
                            }
                        } }.also { running.captcha.close() } }, "qThrone-carrier-output").apply { isDaemon = true; start() }
                        var deadline = System.nanoTime() + timeoutMs * 1_000_000
                        var lastWaitTick=System.nanoTime()
                        var interactionBudget=20L*60*1_000_000_000L
                        while (System.nanoTime() < deadline) {
                            coroutineContext.ensureActive()
                            check(!running.captcha.interactionRequired) { "VK confirmation required; connect this profile before testing" }
                            check(!running.captcha.userCancelled) { "VK confirmation cancelled" }
                            checkStartupFailure()
                            if(running.health.wrongPassword(running.captcha.waiting)) throw IllegalStateException(WRONG_PASSWORD)
                            if(kind in listOf(CarrierKind.QWDTT,CarrierKind.CSQTT) && running.health.needsRestart(running.captcha.waiting,true)) throw TransientStartup()
                            // A stale relay after handover can keep retrying the same failed handshake.
                            // Renew once within the existing startup deadline.
                            if (renewStalledSession && !running.captcha.waiting &&
                                running.health.stalledFirstHandshake()) throw TransientStartup()
                            val now=System.nanoTime()
                            if(running.captcha.waiting) {
                                val paused=(now-lastWaitTick).coerceAtMost(interactionBudget)
                                deadline+=paused;interactionBudget-=paused
                            }
                            lastWaitTick=now
                            val exited = try { child.exitValue(); true } catch (_: IllegalThreadStateException) { false }
                            if(exited) {
                                outputReader.join(200)
                                checkStartupFailure()
                                if (mobileCarrier && running.health.routeInterrupted &&
                                    !running.captcha.userCancelled && !running.captcha.interactionRequired &&
                                    !running.health.wrongPassword(false)) throw TransientStartup()
                                if(kind==CarrierKind.QWDTT && running.unavailableCall.get()) throw UnavailableCall()
                                if(kind in listOf(CarrierKind.QWDTT,CarrierKind.CSQTT) && running.health.transientFailure) throw TransientStartup()
                                error(running.startupFailure.get() ?: "Transport client stopped before becoming ready")
                            }
                            if (socksReady(socksPort, bridgeCredentials)) {
                                moe.matsuri.nb4a.utils.CoreLog.write("[Info] [${kind.name}] Native transport ready")
                                runCatching { onStatus(NativeConnectionStage.CONNECTED) }
                                return@withContext running
                            }
                            checkStartupFailure()
                            delay(100)
                        }
                        throw CarrierStartupTimeout(kind, vkCallRequestFailed.get(), vkReset.get() || vkAttempts.repeatedReset,
                            vkAttempts.repeatedReset, teamsTimeout = teamsAttempts.timedOut,
                            repeatedTeamsTimeout = teamsAttempts.repeatedTimeout, teamsStep = teamsAttempts.timeoutStep)
                    } catch (error: Throwable) {
                        owner?.close()
                        config.parentFile?.deleteRecursively()
                        throw error
                    }
                }
            } catch (error: Throwable) {
                owner?.close()
                throw error
            }
        }

        internal fun socksReady(port: Int, credentials: CarrierBridgeCredentials): Boolean = runCatching {
            // A loopback address alone does not isolate this listener from other Android apps.
            // Reject a client which accepts the no-authentication method, even if auth also works.
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", port), 200)
                socket.soTimeout = 200
                socket.getOutputStream().write(byteArrayOf(5, 1, 0))
                val input = socket.getInputStream()
                if (input.read() != 5 || input.read() != 255) return@runCatching false
            }
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", port), 200)
                socket.soTimeout = 200
                val output = socket.getOutputStream()
                output.write(byteArrayOf(5, 1, 2))
                val input = socket.getInputStream()
                if (input.read() != 5 || input.read() != 2) return@runCatching false
                val username = credentials.username.toByteArray(Charsets.UTF_8)
                val password = credentials.password.toByteArray(Charsets.UTF_8)
                output.write(byteArrayOf(1, username.size.toByte()) + username +
                    byteArrayOf(password.size.toByte()) + password)
                input.read() == 1 && input.read() == 0
            }
        }.getOrDefault(false)
    }
}
