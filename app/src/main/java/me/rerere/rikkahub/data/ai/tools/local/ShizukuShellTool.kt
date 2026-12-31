package me.rerere.rikkahub.data.ai.tools.local

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.service.IShizukuShell
import me.rerere.rikkahub.service.ShizukuShellUserService
import rikka.shizuku.Shizuku

/**
 * MOD r18.5: Shizuku-backed ADB shell tool (shell uid). Off by default in every assistant's local
 * tools, has a hard timeout, bounded output, and requires host-side user approval for anything
 * not provably read-only.
 *
 * MOD r18.9: no longer uses Shizuku.newProcess() reflection (all commands hung with zero output
 * and timed_out=true on Shizuku 13.5 / Android 14). Executes inside a shell-uid Shizuku
 * UserService (same bindUserService transport as VirtualScreenUserService), returns diagnostic
 * fields (pid / service_uid / service_pid / elapsed_ms) and has both inner and outer timeouts.
 *
 * MOD r25 (P0-C): approval lives in the host UI, not in tool arguments. Anything not proven
 * read-only requires a human tap; the model has no parameter to bypass it.
 *
 * MOD r34 (VF-3): command and commands[] are both accepted. A batch is auto-run only when every
 * command is statically proven read-only; otherwise ONE host confirmation card covers the whole
 * batch. Static classification lives in ShizukuShellPolicy and stays fail-closed.
 */
private const val SHIZUKU_SHELL_REQUEST_CODE = 1002
private const val SHELL_DEFAULT_TIMEOUT_MS = 10_000L
private const val SHELL_MAX_TIMEOUT_MS = 30_000L
private const val SHELL_MAX_OUTPUT_CHARS = 12_000
private const val SHELL_BIND_TIMEOUT_MS = 8_000L
private const val SHELL_CALL_GRACE_MS = 5_000L
// r34.1 口径写死：批量上限固定为 8 条（一张确认卡一屏能看完），不随文档漂移
private const val SHELL_MAX_BATCH_COMMANDS = 8
private const val SHELL_MAX_BATCH_TOTAL_MS = 60_000L
private const val SHELL_MAX_COMMAND_CHARS = 8_000
private const val TAG = "ShizukuShell"

/**
 * 永久拒绝：即使会话里点了确认也不执行（变砖/抹盘类不可逆操作）。
 * 其余「有副作用但可逆」的命令不在这里拦，交给用户点确认。
 */
private val neverAllowedPatterns = listOf(
    Regex("""\bmkfs(\.|\s)""", RegexOption.IGNORE_CASE),
    Regex("""\bdd\b[^;&|]*\bof=/dev/(block|sd)""", RegexOption.IGNORE_CASE),
    Regex("""\bwipe\s+(data|userdata)\b""", RegexOption.IGNORE_CASE),
    Regex("""\bflash\b.*\b(partition|boot|recovery)\b""", RegexOption.IGNORE_CASE),
)

internal fun isNeverAllowedShellCommand(command: String): Boolean =
    neverAllowedPatterns.any { it.containsMatchIn(command) }

internal data class ShizukuShellRequest(
    val commands: List<String> = emptyList(),
    val isBatch: Boolean = false,
    val error: String? = null,
)

internal fun parseShizukuShellRequest(args: JsonElement): ShizukuShellRequest {
    val obj = args as? JsonObject ?: return ShizukuShellRequest(error = "arguments must be a JSON object")
    val hasSingle = "command" in obj
    val hasBatch = "commands" in obj
    if (hasSingle == hasBatch) {
        return ShizukuShellRequest(error = "provide exactly one of command or commands")
    }
    if (hasBatch) {
        val arr = obj["commands"] as? JsonArray
            ?: return ShizukuShellRequest(error = "commands must be an array of strings")
        if (arr.isEmpty()) return ShizukuShellRequest(error = "commands must not be empty")
        if (arr.size > SHELL_MAX_BATCH_COMMANDS) {
            return ShizukuShellRequest(error = "too many commands (max $SHELL_MAX_BATCH_COMMANDS)")
        }
        val list = ArrayList<String>(arr.size)
        for (element in arr) {
            val primitive = element as? JsonPrimitive
            if (primitive == null || !primitive.isString) {
                return ShizukuShellRequest(error = "commands must contain strings only")
            }
            val command = primitive.content.trim()
            if (command.isEmpty()) return ShizukuShellRequest(error = "commands must not contain empty strings")
            if (command.length > SHELL_MAX_COMMAND_CHARS) {
                return ShizukuShellRequest(error = "command is too long (max $SHELL_MAX_COMMAND_CHARS chars)")
            }
            list.add(command)
        }
        return ShizukuShellRequest(commands = list, isBatch = true)
    }
    val primitive = obj["command"] as? JsonPrimitive
        ?: return ShizukuShellRequest(error = "command must be a string")
    if (!primitive.isString) return ShizukuShellRequest(error = "command must be a string")
    val command = primitive.content.trim()
    if (command.isEmpty()) return ShizukuShellRequest(error = "command is required")
    if (command.length > SHELL_MAX_COMMAND_CHARS) {
        return ShizukuShellRequest(error = "command is too long (max $SHELL_MAX_COMMAND_CHARS chars)")
    }
    return ShizukuShellRequest(commands = listOf(command), isBatch = false)
}

internal fun needsShizukuShellApproval(request: ShizukuShellRequest): Boolean = when {
    request.error != null -> true
    // 永久禁止的命令直接交给执行阶段拒绝，不弹无意义的确认卡
    request.commands.any { shizukuShellDecision(it) == ShizukuShellDecision.BLOCKED } -> false
    else -> request.commands.any { shizukuShellDecision(it) == ShizukuShellDecision.NEEDS_CONFIRMATION }
}

/** r34.1: 批量顶层判读与逐条 policy_reason 同源，按 fail-closed 优先级取最严重的失败原因。 */
internal fun assessShizukuShellBatch(commands: List<String>): ShellCommandVerdict {
    val verdicts = commands.map(::assessShizukuShellCommand)
    if (verdicts.all { it.readOnly }) {
        return ShellCommandVerdict(true, ShizukuPolicyReason.READONLY)
    }
    val worst = verdicts.filter { !it.readOnly }.maxWith(
        compareBy<ShellCommandVerdict> { it.reason.priority }.thenBy { it.reason.ordinal }
    )
    return ShellCommandVerdict(false, worst.reason)
}

/**
 * Keeps one Shizuku UserService connection alive for the shell tool so repeated calls don't
 * respawn the shell-uid process each time. Mirrors VirtualScreenManager's binding pattern.
 */
internal class ShizukuShellServiceHolder(context: Context) {
    private val appContext = context.applicationContext
    private val userServiceArgs: Shizuku.UserServiceArgs by lazy {
        Shizuku.UserServiceArgs(ComponentName(appContext, ShizukuShellUserService::class.java))
            .daemon(false)
            .processNameSuffix("shell")
            // bump the low digits per mod build so Shizuku never reuses a stale service process/dex
            .version(BuildConfig.VERSION_CODE.toInt() * 1000 + 21)
    }

    @Volatile
    private var service: IShizukuShell? = null
    private val lock = Any()

    suspend fun acquire(): IShizukuShell {
        service?.let { return it }
        var bindError: String? = null
        val bound = withTimeoutOrNull(SHELL_BIND_TIMEOUT_MS) {
            suspendCancellableCoroutine<IShizukuShell?> { cont ->
                synchronized(lock) {
                    service?.let {
                        if (cont.isActive) cont.resumeWith(Result.success(it))
                        return@synchronized
                    }
                    val conn = object : ServiceConnection {
                        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                            val svc = runCatching { IShizukuShell.Stub.asInterface(binder) }.getOrNull()
                            if (svc != null) {
                                service = svc
                                if (cont.isActive) cont.resumeWith(Result.success(svc))
                            } else if (cont.isActive) {
                                bindError = "service binder is null"
                                cont.resumeWith(Result.success(null))
                            }
                        }

                        override fun onServiceDisconnected(name: ComponentName?) {
                            service = null
                        }
                    }
                    runCatching { Shizuku.bindUserService(userServiceArgs, conn) }
                        .onFailure {
                            bindError = "${it.javaClass.simpleName}: ${it.message}"
                            runCatching { Shizuku.unbindUserService(userServiceArgs, conn, true) }
                            if (cont.isActive) cont.resumeWith(Result.success(null))
                        }
                    cont.invokeOnCancellation {
                        if (service == null) {
                            runCatching { Shizuku.unbindUserService(userServiceArgs, conn, false) }
                        }
                    }
                }
            }
        }
        return bound ?: throw IllegalStateException(
            "Failed to bind Shizuku shell service ${bindError?.let {
                "($it)"
            } ?: "(timeout ${SHELL_BIND_TIMEOUT_MS}ms)"}"
        )
    }

    fun invalidate(target: IShizukuShell) {
        if (service === target) service = null
    }
}

internal fun buildShizukuShellTool(context: Context): Tool {
    val holder = ShizukuShellServiceHolder(context)
    return Tool(
        name = "shizuku_shell",
        description = """
            Run one or more ADB shell commands (sh -c) as the Shizuku shell user (uid 2000, same privilege as adb shell).
            Requires Shizuku service running and permission granted; if not granted the first call requests
            Shizuku permission and asks the user to allow it, then retry.
            Use command for one command, or commands (array, max 8) to submit a batch in one call. Commands are executed
            sequentially. A command is auto-approved ONLY when every shell segment is statically proven read-only
            (ordinary queries, pipes between read-only commands, simple quotes, harmless >/dev/null or 2>&1).
            If ANY command or segment cannot be proven read-only, the host shows ONE in-app confirmation card listing
            every command with Read-only / Needs confirmation labels; only the human user can approve or deny it and
            you cannot approve it yourself. If the user denies, none of the batch runs — do not retry the same command
            a different way, explain what you wanted to do instead. Prefer a commands[] batch for multiple read-only
            queries so the user is not asked repeatedly. mkfs / dd to /dev/block / wipe data / flashing partitions are
            refused unconditionally. Timeout defaults to 10s per command (max 30s), batch total budget is 60s; stdout
            and stderr are capped and longer output sets truncated=true. Do not use this for interactive or
            long-running commands; there is no stdin. Every result (single and each batch item) includes read_only
            and policy_reason (enum code, deterministic fail-closed priority); user denial on the approval card is
            reported separately as user_denial_reason.
        """.trimIndent().replace("\n", " "),
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("command", buildJsonObject {
                        put("type", "string")
                        put("description", "Single shell command. Mutually exclusive with commands.")
                    })
                    put("commands", buildJsonObject {
                        put("type", "array")
                        put("items", buildJsonObject { put("type", "string") })
                        put("description", "Batch of 1-8 shell commands run sequentially in one call. Mutually exclusive with command.")
                    })
                    put("timeout_ms", buildJsonObject {
                        put("type", "integer")
                        put("description", "Per-command timeout in milliseconds (default 10000, max 30000).")
                    })
                },
                required = emptyList()
            )
        },
        // MOD r25/r34：审批权归宿主 UI。只读命令自动放行；写入或无法证明只读的命令整批交给用户点一次确认。
        needsApproval = { args ->
            needsShizukuShellApproval(parseShizukuShellRequest(args))
        },
        execute = { args ->
            fun text(value: String) = listOf(UIMessagePart.Text(value))
            fun err(
                message: String,
                timedOut: Boolean = false,
                readOnly: Boolean = false,
                policyReason: ShizukuPolicyReason = ShizukuPolicyReason.INVALID_REQUEST,
                batch: Boolean? = null,
            ) = text(
                buildJsonObject {
                    put("error", message)
                    put("exit_code", -1)
                    put("timed_out", timedOut)
                    put("stdout", "")
                    put("stderr", "")
                    put("truncated", false)
                    put("mechanism", "shizuku_user_service")
                    put("read_only", readOnly)
                    put("policy_reason", policyReason.code)
                    if (batch != null) put("batch", batch)
                }.toString()
            )

            val json = args.jsonObject
            val request = parseShizukuShellRequest(args)
            if (request.error != null) {
                return@Tool err(
                    request.error,
                    policyReason = ShizukuPolicyReason.INVALID_REQUEST,
                    batch = if ("commands" in json) true else null,
                )
            }
            // 所有响应都带策略判读字段；单条与批量的 reason 名字统一为 policy_reason，
            // 与 AgentLoop 用户拒绝时写入的 user_denial_reason 严格分开。
            val singleVerdict = if (request.isBatch) null else assessShizukuShellCommand(request.commands[0])
            val batchVerdict = if (request.isBatch) assessShizukuShellBatch(request.commands) else null
            val topReadOnly = singleVerdict?.readOnly ?: batchVerdict?.readOnly ?: false
            val topReason = singleVerdict?.reason ?: batchVerdict?.reason ?: ShizukuPolicyReason.INVALID_REQUEST
            // MOD r25/r34：永久拒绝项在执行前整批拦截，人类确认也不能放行。
            val blockedIndex = request.commands.indexOfFirst {
                assessShizukuShellCommand(it).reason == ShizukuPolicyReason.NEVER_ALLOWED
            }
            val blocked = request.commands.getOrNull(blockedIndex)
            if (blocked != null) {
                return@Tool text(
                    buildJsonObject {
                        put("error", "Refused: command #${blockedIndex + 1} can wipe the device (mkfs / dd to block device / wipe data / flash partition) and is never executed by this tool; the whole batch was not run.")
                        put("exit_code", -1)
                        put("timed_out", false)
                        put("stdout", "")
                        put("stderr", "")
                        put("truncated", false)
                        put("mechanism", "shizuku_user_service")
                        put("read_only", false)
                        put("policy_reason", ShizukuPolicyReason.NEVER_ALLOWED.code)
                        if (request.isBatch) {
                            put("batch", true)
                            put("blocked_index", blockedIndex)
                            put("blocked_command", blocked)
                            put("count", request.commands.size)
                            put("results", buildJsonArray { })
                        }
                    }.toString()
                )
            }
            val timeoutMs = (json["timeout_ms"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
                ?: SHELL_DEFAULT_TIMEOUT_MS).coerceIn(1_000L, SHELL_MAX_TIMEOUT_MS)

            // Shizuku binder / permission preflight
            val binderAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
            if (!binderAlive) {
                return@Tool err(
                    "Shizuku service is not running. Ask the user to open Shizuku and activate it, then retry.",
                    readOnly = topReadOnly,
                    policyReason = topReason,
                    batch = if (request.isBatch) true else null,
                )
            }
            val granted = runCatching {
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)
            if (!granted) {
                try {
                    withContext(Dispatchers.Main.immediate) {
                        Shizuku.requestPermission(SHIZUKU_SHELL_REQUEST_CODE)
                    }
                } catch (error: Throwable) {
                    return@Tool err(
                        "Shizuku permission not granted and request failed: ${error.message}",
                        readOnly = topReadOnly,
                        policyReason = topReason,
                        batch = if (request.isBatch) true else null,
                    )
                }
                return@Tool err(
                    "Shizuku permission not granted. A permission dialog was requested; ask the user to allow Shizuku access, then retry this tool.",
                    readOnly = topReadOnly,
                    policyReason = topReason,
                    batch = if (request.isBatch) true else null,
                )
            }

            withContext(Dispatchers.IO) {
                val startedAt = SystemClock.elapsedRealtime()
                val service = try {
                    holder.acquire()
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Log.w(TAG, "bind shell service failed", t)
                    return@withContext err(
                        "Failed to start Shizuku shell service: ${t.message ?: t.javaClass.simpleName}",
                        readOnly = topReadOnly,
                        policyReason = topReason,
                        batch = if (request.isBatch) true else null,
                    )
                }
                if (request.isBatch) {
                    val perCommandMaxChars = (SHELL_MAX_OUTPUT_CHARS / request.commands.size).coerceAtLeast(1_000)
                    val batchCoroutineContext = currentCoroutineContext()
                    val results = buildJsonArray {
                        request.commands.forEachIndexed { index, command ->
                            // 批次被取消后立刻停下，不能再把剩余命令跑完并吞掉取消异常
                            batchCoroutineContext.ensureActive()
                            val policy = assessShizukuShellCommand(command)
                            val readOnly = policy.readOnly
                            val elapsedBefore = SystemClock.elapsedRealtime() - startedAt
                            val remaining = SHELL_MAX_BATCH_TOTAL_MS - elapsedBefore
                            if (remaining < 200L) {
                                add(
                                    buildJsonObject {
                                        put("index", index)
                                        put("command", command)
                                        put("read_only", readOnly)
                                        put("policy_reason", policy.reason.code)
                                        put("error", "batch time budget exhausted before this command ran")
                                        put("exit_code", -1)
                                        put("timed_out", true)
                                        put("stdout", "")
                                        put("stderr", "")
                                        put("truncated", false)
                                        put("mechanism", "shizuku_user_service")
                                    }
                                )
                            } else {
                                val effectiveTimeoutMs = minOf(timeoutMs, remaining).coerceAtLeast(200L)
                                val commandStartedAt = SystemClock.elapsedRealtime()
                                var failure: String? = null
                                val raw = try {
                                    withTimeoutOrNull(effectiveTimeoutMs + SHELL_CALL_GRACE_MS) {
                                        service.execShell(command, effectiveTimeoutMs.toInt(), perCommandMaxChars)
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (t: Throwable) {
                                    holder.invalidate(service)
                                    failure = "Shizuku shell service call failed: ${t.javaClass.simpleName}: ${t.message.orEmpty()}"
                                    Log.w(TAG, "execShell binder call failed in batch", t)
                                    null
                                }
                                val clientElapsed = SystemClock.elapsedRealtime() - commandStartedAt
                                if (raw == null) {
                                    val message = failure
                                        ?: "Shizuku shell service did not respond within ${effectiveTimeoutMs + SHELL_CALL_GRACE_MS}ms"
                                    add(
                                        buildJsonObject {
                                            put("index", index)
                                            put("command", command)
                                            put("read_only", readOnly)
                                            put("policy_reason", policy.reason.code)
                                            put("error", message)
                                            put("exit_code", -1)
                                            put("timed_out", failure == null)
                                            put("stdout", "")
                                            put("stderr", "")
                                            put("truncated", false)
                                            put("mechanism", "shizuku_user_service")
                                            put("client_elapsed_ms", clientElapsed)
                                        }
                                    )
                                } else {
                                    val merged = runCatching {
                                        val obj = Json.parseToJsonElement(raw).jsonObject
                                        buildJsonObject {
                                            obj.forEach { (key, value) -> put(key, value) }
                                            put("index", index)
                                            put("command", command)
                                            put("read_only", readOnly)
                                            put("policy_reason", policy.reason.code)
                                            put("mechanism", "shizuku_user_service")
                                            put("client_elapsed_ms", clientElapsed)
                                        }.toString()
                                    }.getOrElse {
                                        buildJsonObject {
                                            put("index", index)
                                            put("command", command)
                                            put("read_only", readOnly)
                                            put("policy_reason", policy.reason.code)
                                            put("raw", raw)
                                            put("mechanism", "shizuku_user_service")
                                            put("client_elapsed_ms", clientElapsed)
                                        }.toString()
                                    }
                                    add(Json.parseToJsonElement(merged))
                                }
                            }
                        }
                    }
                    val readonlyCount = request.commands.count { assessShizukuShellCommand(it).readOnly }
                    val batchResult = buildJsonObject {
                        put("batch", true)
                        put("count", request.commands.size)
                        put("readonly_count", readonlyCount)
                        put("approval_required_count", request.commands.size - readonlyCount)
                        put("all_read_only", readonlyCount == request.commands.size)
                        put("read_only", readonlyCount == request.commands.size)
                        put("policy_reason", batchVerdict!!.reason.code)
                        put("results", results)
                        put("mechanism", "shizuku_user_service")
                        put("client_elapsed_ms", SystemClock.elapsedRealtime() - startedAt)
                    }.toString()
                    Log.i(TAG, "batch done count=${request.commands.size} elapsed=${SystemClock.elapsedRealtime() - startedAt}ms")
                    text(batchResult)
                } else {
                    val command = request.commands[0]
                    val policy = singleVerdict!!
                    val raw = try {
                        // 外层兜底：服务端内部有 timeoutMs 硬超时 + 进程强杀，这里只防 binder 调用本身失控
                        withTimeoutOrNull(timeoutMs + SHELL_CALL_GRACE_MS) {
                            service.execShell(command, timeoutMs.toInt(), SHELL_MAX_OUTPUT_CHARS)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        holder.invalidate(service)
                        Log.w(TAG, "execShell binder call failed", t)
                        return@withContext err(
                            "Shizuku shell service call failed: ${t.javaClass.simpleName}: ${t.message.orEmpty()}",
                            readOnly = policy.readOnly,
                            policyReason = policy.reason,
                        )
                    }
                    if (raw == null) {
                        Log.w(TAG, "execShell returned no result within outer timeout")
                        return@withContext err(
                            "Shizuku shell service did not respond within ${timeoutMs + SHELL_CALL_GRACE_MS}ms",
                            timedOut = true,
                            readOnly = policy.readOnly,
                            policyReason = policy.reason,
                        )
                    }
                    val clientElapsed = SystemClock.elapsedRealtime() - startedAt
                    val merged = runCatching {
                        val obj = Json.parseToJsonElement(raw).jsonObject
                        buildJsonObject {
                            obj.forEach { (key, value) -> put(key, value) }
                            put("read_only", policy.readOnly)
                            put("policy_reason", policy.reason.code)
                            put("mechanism", "shizuku_user_service")
                            put("client_elapsed_ms", clientElapsed)
                        }.toString()
                    }.getOrElse {
                        buildJsonObject {
                            put("raw", raw)
                            put("read_only", policy.readOnly)
                            put("policy_reason", policy.reason.code)
                            put("mechanism", "shizuku_user_service")
                            put("client_elapsed_ms", clientElapsed)
                        }.toString()
                    }
                    Log.i(TAG, "done client_elapsed=${clientElapsed}ms $raw")
                    text(merged)
                }
            }
        }
    )
}

internal data class InternalShizukuShellResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val error: String?,
)

/**
 * 仅供应用自身保活逻辑（如无障碍条目补回）复用 Shizuku shell 通道执行极少数固定命令。
 * 不经过模型工具，不接受用户输入，也不用于替代 shizuku_shell 工具。
 */
internal object ShizukuInternalShell {
    private const val TAG_INTERNAL = "ShizukuInternalShell"
    private const val MAX_OUTPUT_CHARS = 8_000
    private const val CALL_GRACE_MS = 1_500L

    @Volatile
    private var holder: ShizukuShellServiceHolder? = null
    private val holderLock = Any()

    private fun holder(context: Context): ShizukuShellServiceHolder {
        holder?.let { return it }
        return synchronized(holderLock) {
            holder ?: ShizukuShellServiceHolder(context.applicationContext).also { holder = it }
        }
    }

    suspend fun exec(
        context: Context,
        command: String,
        timeoutMs: Int = 4_000,
    ): InternalShizukuShellResult {
        val serviceHolder = holder(context)
        val service = try {
            withTimeoutOrNull(timeoutMs + CALL_GRACE_MS) { serviceHolder.acquire() }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w(TAG_INTERNAL, "bind failed", t)
            return InternalShizukuShellResult(-1, "", "", "bind failed: ${t.javaClass.simpleName}: ${t.message.orEmpty()}")
        }
        if (service == null) {
            return InternalShizukuShellResult(-1, "", "", "bind timed out")
        }
        val raw = try {
            withTimeoutOrNull(timeoutMs + CALL_GRACE_MS) {
                service.execShell(command, timeoutMs, MAX_OUTPUT_CHARS)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            serviceHolder.invalidate(service)
            Log.w(TAG_INTERNAL, "execShell failed", t)
            return InternalShizukuShellResult(-1, "", "", "execShell failed: ${t.javaClass.simpleName}: ${t.message.orEmpty()}")
        }
        if (raw == null) {
            serviceHolder.invalidate(service)
            return InternalShizukuShellResult(-1, "", "", "execShell timed out")
        }
        return try {
            val obj = Json.parseToJsonElement(raw).jsonObject
            InternalShizukuShellResult(
                exitCode = obj["exit_code"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: -1,
                stdout = obj["stdout"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                stderr = obj["stderr"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                error = obj["error"]?.jsonPrimitive?.contentOrNull,
            )
        } catch (t: Throwable) {
            Log.w(TAG_INTERNAL, "parse result failed: $raw", t)
            InternalShizukuShellResult(-1, "", "", "parse result failed: ${t.message.orEmpty()}")
        }
    }
}