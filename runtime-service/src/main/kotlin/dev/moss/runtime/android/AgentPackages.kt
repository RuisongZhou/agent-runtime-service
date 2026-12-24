package dev.moss.runtime.android

import android.content.pm.PackageManager
import android.os.Binder
import android.os.Process
import android.os.UserHandle
import dev.moss.runtime.contract.sha256
import dev.moss.runtime.policy.AppIdentity

internal class AgentPackages(private val packages: PackageManager) {
    fun uidOf(packageName: String): Int? {
        val token = Binder.clearCallingIdentity()
        return try {
            packages.getPackageUid(packageName, PackageManager.PackageInfoFlags.of(0))
        } catch (_: PackageManager.NameNotFoundException) {
            null
        } catch (_: RuntimeException) {
            null
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    fun resolve(uid: Int): AppIdentity? {
        if (!Process.isApplicationUid(uid) || UserHandle.getUserHandleForUid(uid) != Process.myUserHandle()) return null
        val token = Binder.clearCallingIdentity()
        return try {
            val name = packages.getPackagesForUid(uid)?.singleOrNull() ?: return null
            val info = packages.getPackageInfo(name, PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()))
            if (info.packageName != name || info.applicationInfo?.uid != uid || info.sharedUserId != null) return null
            val signer = info.signingInfo?.apkContentsSigners?.singleOrNull() ?: return null
            AppIdentity(name, sha256(signer.toByteArray()))
        } catch (_: PackageManager.NameNotFoundException) {
            null
        } catch (_: RuntimeException) {
            null
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }
}
