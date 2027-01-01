package com.kylinos.ai.capability.android

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.database.ContentObserver
import android.net.InetAddresses
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.kylinos.ai.capability.BuildConfig
import com.kylinos.ai.capability.R
import com.kylinos.ai.capability.RuntimeConfig
import com.kylinos.ai.capability.RuntimeCore
import com.kylinos.ai.capability.RuntimePlatform
import com.kylinos.ai.capability.observe.Telemetry
import com.kylinos.ai.capability.policy.Pairings
import com.kylinos.ai.capability.resource.FileHoldStore
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.Executors

/** Owns the only RuntimeCore of the device. The process hosts nothing else. */
open class RuntimeApplication : Application() {
    lateinit var core: RuntimeCore
        private set
    lateinit var guests: GuestEndpoint
        private set
    internal lateinit var pairings: Pairings
        private set
    @Volatile var foreground = false
        internal set

    private val selfConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) = Unit
        override fun onServiceDisconnected(name: ComponentName) = Unit
    }

    override fun onCreate() {
        super.onCreate()
        val telemetry = Telemetry { line, error -> if (error == null) Log.i(TAG, line) else Log.e(TAG, line, error) }
        val config = config()
        val dynamic = if (resources.getBoolean(R.bool.dynamic_service_signers)) observeSigners(telemetry) else null
        val trust = SignerTrust(resources.getStringArray(R.array.trusted_service_signers).asList(), dynamic, telemetry)
        val bindCallbacks = Executors.newSingleThreadExecutor { Thread(it, "runtime-bind").apply { isDaemon = true } }
        val apps = AgentPackages(packageManager)
        pairings = Pairings(
            File(noBackupFilesDir, "agents.json"), telemetry, SystemClock::elapsedRealtime,
            resolve = apps::resolve, installedUid = apps::uidOf, label = apps::label,
            serviceFile = File(noBackupFilesDir, "services.json"),
        )
        core = RuntimeCore(
            RuntimePlatform(
                scanner = InstalledPackageScanner(this, trust),
                binder = AndroidServiceBinder(this, bindCallbacks),
                holdStore = FileHoldStore(File(filesDir, "holds.json"), bootMarker()),
                fileStorage = DescriptorStorage(cacheDir),
                buildId = BuildConfig.BUILD_ID,
                callingUid = Binder::getCallingUid,
                policy = pairings,
            ),
            telemetry,
            config,
        )
        pairings.onChange = core::policyChanged
        PackageMonitor(::onPackageChanged).register(this)
        core.start()
        guests = GuestEndpoint(core, config, telemetry, pairings)
        if (resources.getBoolean(R.bool.guest_gateway_socket)) guests.listen(GUEST_SOCKET)
        guestAddress()?.let(guests::listen)
        // The console binds to these without starting them, which works only while they exist.
        for (component in listOf(RuntimeDiagnosticsService::class.java, AgentAccessService::class.java)) {
            bindService(Intent(this, component), selfConnection, BIND_AUTO_CREATE)
        }
    }

    protected open fun config() = RuntimeConfig()

    /** Where virtual machines reach the Runtime over TCP, or null when the build does not offer that. */
    internal fun guestAddress(): InetSocketAddress? {
        val text = resources.getString(R.string.guest_address).ifEmpty { return null }
        return InetSocketAddress(InetAddresses.parseNumericAddress(text.substringBeforeLast(':')), text.substringAfterLast(':').toInt())
    }

    protected open fun onPackageChanged(packageName: String) = core.catalog.refreshPackage(packageName)

    private fun observeSigners(telemetry: Telemetry): (() -> String?)? {
        val observer = object : ContentObserver(Handler(mainLooper)) {
            override fun onChange(selfChange: Boolean) = core.catalog.refreshAll(trustChanged = true)
        }
        try {
            contentResolver.registerContentObserver(Settings.Global.getUriFor(TRUSTED_SIGNERS), false, observer)
        } catch (error: SecurityException) {
            telemetry.failure("signer_setting_observe", error)
            return null
        }
        return { Settings.Global.getString(contentResolver, TRUSTED_SIGNERS) }
    }

    /** Changes with every boot, which is what invalidates holds of the previous one. */
    private fun bootMarker(): String = "boot-${Settings.Global.getInt(contentResolver, Settings.Global.BOOT_COUNT, 0)}"

    private companion object {
        const val TRUSTED_SIGNERS = "capability_runtime_trusted_signers"
        const val TAG = "Runtime"
        const val GUEST_SOCKET = "com.kylinos.ai.capability.guest"
    }
}
