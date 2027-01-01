package com.kylinos.ai.capability.android

import android.content.pm.PackageManager
import android.os.Binder
import android.os.Process
import android.os.UserHandle
import com.kylinos.ai.capability.contract.sha256
import com.kylinos.ai.capability.policy.AppIdentity
import com.kylinos.ai.capability.policy.readableName

internal class AgentPackages(private val packages: PackageManager) {
    fun uidOf(packageName: String): Int? = query {
        packages.getPackageUid(packageName, PackageManager.PackageInfoFlags.of(0))
    }

    fun label(packageName: String, uid: Int): String? = query {
        val app = packages.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0))
        if (app.uid != uid || app.packageName != packageName) return@query null
        val text = app.nonLocalizedLabel ?: if (app.labelRes != 0) packages.getText(packageName, app.labelRes, app) else null
        text?.let { readableName(it.toString()).ifBlank { null } }
    }

    fun resolve(uid: Int): AppIdentity? {
        if (!Process.isApplicationUid(uid) || UserHandle.getUserHandleForUid(uid) != Process.myUserHandle()) return null
        return query {
            val name = packages.getPackagesForUid(uid)?.singleOrNull() ?: return null
            val info = packages.getPackageInfo(name, PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()))
            if (info.packageName != name || info.applicationInfo?.uid != uid || info.sharedUserId != null) return null
            val signer = info.signingInfo?.apkContentsSigners?.singleOrNull() ?: return null
            AppIdentity(name, sha256(signer.toByteArray()))
        }
    }

    private inline fun <T> query(action: () -> T?): T? {
        val token = Binder.clearCallingIdentity()
        return try {
            action()
        } catch (_: PackageManager.NameNotFoundException) {
            null
        } catch (_: RuntimeException) {
            null
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }
}
