package io.github.scrcpyweb.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import io.github.scrcpyweb.BuildConfig
import io.github.scrcpyweb.LogBuffer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeout
import rikka.shizuku.Shizuku

data class ShizukuStatus(
    val binderAlive: Boolean = false,
    val permissionGranted: Boolean = false,
    val serviceBound: Boolean = false,
    val shellUid: Int = -1
)

class ShizukuController(private val context: Context) {

    companion object {
        const val REQUEST_CODE_SHIZUKU = 1001
        private const val BIND_TIMEOUT_MS = 10_000L
    }

    private val _status = MutableStateFlow(ShizukuStatus())
    val status: StateFlow<ShizukuStatus> = _status.asStateFlow()

    @Volatile
    private var shellService: IScrcpyShellService? = null

    @Volatile
    private var bindDeferred: CompletableDeferred<IScrcpyShellService>? = null

    private var listenersRegistered = false

    private val userServiceArgs: Shizuku.UserServiceArgs by lazy {
        Shizuku.UserServiceArgs(ComponentName(context, ScrcpyShellService::class.java))
            .daemon(false)
            .processNameSuffix("scrcpy_shell")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        LogBuffer.log("Shizuku binder received")
        refreshStatus()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        LogBuffer.log("Shizuku binder died")
        shellService = null
        bindDeferred?.cancel()
        bindDeferred = null
        _status.value = ShizukuStatus(binderAlive = false, permissionGranted = false, serviceBound = false)
    }

    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == REQUEST_CODE_SHIZUKU) {
            val granted = grantResult == PackageManager.PERMISSION_GRANTED
            LogBuffer.log("Shizuku permission result: granted=$granted")
            refreshStatus()
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (service == null || !service.pingBinder()) {
                LogBuffer.log("Shizuku UserService connected with null/dead binder")
                return
            }
            val stub = IScrcpyShellService.Stub.asInterface(service)
            shellService = stub
            val uid = try {
                stub.uid
            } catch (_: Throwable) {
                -1
            }
            LogBuffer.log("Shizuku UserService connected (uid=$uid)")
            _status.value = _status.value.copy(serviceBound = true, shellUid = uid)
            bindDeferred?.complete(stub)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            LogBuffer.log("Shizuku UserService disconnected")
            shellService = null
            _status.value = _status.value.copy(serviceBound = false, shellUid = -1)
        }
    }

    fun register() {
        if (listenersRegistered) return
        listenersRegistered = true
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        Shizuku.addRequestPermissionResultListener(permissionResultListener)
        refreshStatus()
    }

    fun unregister() {
        if (!listenersRegistered) return
        listenersRegistered = false
        Shizuku.removeBinderReceivedListener(binderReceivedListener)
        Shizuku.removeBinderDeadListener(binderDeadListener)
        Shizuku.removeRequestPermissionResultListener(permissionResultListener)
    }

    fun refreshStatus(): ShizukuStatus {
        val alive = try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
        val granted = if (alive) {
            try {
                !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            } catch (_: Throwable) {
                false
            }
        } else {
            false
        }
        val current = _status.value.copy(
            binderAlive = alive,
            permissionGranted = granted,
            serviceBound = shellService != null && (shellService?.asBinder()?.pingBinder() == true)
        )
        _status.value = current
        return current
    }

    fun requestPermission() {
        val st = refreshStatus()
        if (!st.binderAlive) {
            LogBuffer.log("Cannot request Shizuku permission: Shizuku is not running")
            return
        }
        if (st.permissionGranted) return
        Shizuku.requestPermission(REQUEST_CODE_SHIZUKU)
    }

    suspend fun ensureBound(): IScrcpyShellService {
        val existing = shellService
        if (existing != null && existing.asBinder().pingBinder()) {
            return existing
        }
        val st = refreshStatus()
        check(st.binderAlive) { "Shizuku is not running. Start Shizuku via Wireless Debugging first." }
        check(st.permissionGranted) { "Shizuku permission not granted. Grant permission in the app." }

        val deferred = CompletableDeferred<IScrcpyShellService>()
        bindDeferred = deferred
        try {
            Shizuku.bindUserService(userServiceArgs, serviceConnection)
            return withTimeout(BIND_TIMEOUT_MS) {
                deferred.await()
            }
        } catch (t: Throwable) {
            bindDeferred = null
            throw t
        }
    }

    fun getBoundService(): IScrcpyShellService? {
        val svc = shellService
        return if (svc != null && svc.asBinder().pingBinder()) svc else null
    }

    fun unbind() {
        try {
            shellService?.stopScrcpyBridge()
        } catch (_: Throwable) {
        }
        try {
            Shizuku.unbindUserService(userServiceArgs, serviceConnection, true)
        } catch (_: Throwable) {
        }
        shellService = null
        _status.value = _status.value.copy(serviceBound = false, shellUid = -1)
    }
}
