package dev.dpvr.g5.mcp

import android.content.Context
import dev.dpvr.g5.BuildConfig
import dev.dpvr.g5.core.SettingsRepository
import fi.iki.elonen.NanoHTTPD
import io.github.wettyserial.g5.G5Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * MCP サーバーのライフサイクル管理。
 * [dev.dpvr.g5.service.G5ConnectionService] にぶら下がり、設定が ON の間だけポート 8765 で待受ける。
 */
object McpRuntime {
    private val lock = Any()
    private var attachedScope: CoroutineScope? = null
    private var watchJob: Job? = null
    private var server: McpHttpServer? = null
    private var gateway: G5McpGateway? = null

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    /** 常駐サービスの scope で 1 回だけ呼ぶ（同一 scope には冪等）。 */
    fun start(ctx: Context, scope: CoroutineScope) {
        val c = ctx.applicationContext
        val repo = SettingsRepository.get(c)
        synchronized(lock) {
            if (attachedScope === scope) return
            stopServerLocked()
            watchJob?.cancel()
            attachedScope = scope
            watchJob = scope.launch {
                repo.settings
                    .map { it.mcpEnabled to it.mcpToken.isNotBlank() }
                    .distinctUntilChanged()
                    .collect { (enabled, hasToken) ->
                        withContext(Dispatchers.IO) {
                            if (enabled && hasToken) {
                                startServerIfNeeded(c, scope, repo)
                            } else {
                                stopServer()
                            }
                        }
                    }
            }
        }
    }

    /** 常駐サービスの破棄時に呼ぶ。サーバーを止めて古い scope を手放す。 */
    fun detach(scope: CoroutineScope) {
        synchronized(lock) {
            if (attachedScope !== scope) return
            attachedScope = null
            watchJob?.cancel()
            watchJob = null
            stopServerLocked()
        }
    }

    private fun startServerIfNeeded(
        appContext: Context,
        serviceScope: CoroutineScope,
        repo: SettingsRepository,
    ) {
        synchronized(lock) {
            if (attachedScope !== serviceScope) return
            if (server != null) return
            val gw = G5McpGateway(appContext, serviceScope)
            val handler = McpProtocolHandler(
                gateway = gw,
                serverVersion = BuildConfig.VERSION_NAME,
                onToolLog = { tool, ok ->
                    G5Log.i("MCP tool=$tool ${if (ok) "ok" else "err"}")
                },
            )
            val srv = McpHttpServer(
                port = McpNetwork.DEFAULT_PORT,
                tokenProvider = { repo.settings.value.mcpToken },
                handler = handler,
            )
            try {
                srv.start(NanoHTTPD.SOCKET_READ_TIMEOUT, true)
                gateway = gw
                server = srv
                _running.value = true
                G5Log.i("MCP server started port=${McpNetwork.DEFAULT_PORT}")
            } catch (e: Exception) {
                gw.cancelTimers()
                runCatching { srv.stop() }
                _running.value = false
                G5Log.i("ERR MCP server start ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    private fun stopServer() {
        synchronized(lock) {
            stopServerLocked()
        }
    }

    private fun stopServerLocked() {
        val srv = server
        val gw = gateway
        server = null
        gateway = null
        gw?.cancelTimers()
        if (srv != null) {
            runCatching { srv.stop() }
            G5Log.i("MCP server stopped")
        }
        _running.value = false
    }
}
