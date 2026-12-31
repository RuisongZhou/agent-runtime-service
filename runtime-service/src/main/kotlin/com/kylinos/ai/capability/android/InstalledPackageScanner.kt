package com.kylinos.ai.capability.android

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.AssetManager
import com.kylinos.ai.capability.catalog.Candidate
import com.kylinos.ai.capability.catalog.CatalogEntry
import com.kylinos.ai.capability.catalog.CatalogIssue
import com.kylinos.ai.capability.catalog.ComponentIdentity
import com.kylinos.ai.capability.catalog.PackageScanner
import com.kylinos.ai.capability.catalog.ServiceTrust
import com.kylinos.ai.capability.contract.ContractNames
import com.kylinos.ai.capability.contract.DescriptorException
import com.kylinos.ai.capability.contract.DescriptorParser
import com.kylinos.ai.capability.contract.InterfaceVersions
import com.kylinos.ai.capability.contract.PackageFiles
import com.kylinos.ai.capability.contract.VersionRange
import com.kylinos.ai.capability.contract.sha256
import java.io.FileNotFoundException
import java.io.IOException

/** Finds Services by the shared action and reads their declarations from the APK. Starts no process. */
class InstalledPackageScanner(private val context: Context, private val trust: SignerTrust) : PackageScanner {
    private val packages: PackageManager = context.packageManager
    private val runtimeSigner by lazy { digest(packageInfo(context.packageName)) }

    /** Validated results of the previous scan, so a full rescan only reads what changed. */
    private var known = emptyMap<ComponentIdentity, Candidate>()

    override fun scanAll(): List<Candidate> {
        if (trust.reload()) known = emptyMap()
        val fresh = LinkedHashMap<ComponentIdentity, Candidate>()
        val result = query(null).mapNotNull { scan(it, fresh) }
        known = fresh
        return result
    }

    override fun scanPackage(packageName: String): List<Candidate> = query(packageName).mapNotNull { scan(it, null) }

    override fun isCurrent(identity: ComponentIdentity): Boolean = try {
        // Fails when the component is disabled or gone.
        val service = packages.getServiceInfo(ComponentName(identity.packageName, identity.className), PackageManager.ComponentInfoFlags.of(0))
        service.exported && service.permission == ContractNames.PERMISSION_BIND_CAPABILITY_SERVICE &&
            identity == identityOf(packageInfo(identity.packageName), identity.className)
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    override fun isInstalled(packageName: String): Boolean = try {
        packages.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
        true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    private fun query(packageName: String?): List<ServiceInfo> =
        packages.queryIntentServices(
            Intent(ContractNames.ACTION_CAPABILITY_SERVICE).setPackage(packageName),
            PackageManager.ResolveInfoFlags.of(PackageManager.GET_META_DATA.toLong()),
        ).map { it.serviceInfo }.distinctBy { it.packageName to it.name }

    /** Returns null when the package disappeared during the scan. */
    private fun scan(service: ServiceInfo, fresh: MutableMap<ComponentIdentity, Candidate>?): Candidate? {
        val info = try {
            packageInfo(service.packageName)
        } catch (e: PackageManager.NameNotFoundException) {
            return null
        }
        val identity = identityOf(info, service.name)
        if (service.applicationInfo.uid != identity.uid || service.applicationInfo.sourceDir != info.applicationInfo?.sourceDir) return null
        val candidate = known[identity] ?: try {
            validate(service, identity)
        } catch (_: RuntimeException) {
            Candidate.Rejected(CatalogIssue(service.packageName, service.name, null, null,
                CatalogIssue.Code.INVALID_DESCRIPTOR, "cannot read the declaration"))
        }
        fresh?.put(identity, candidate)
        return candidate
    }

    override fun signerOf(packageName: String): String? = try {
        digest(packageInfo(packageName))
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }

    private fun digest(info: PackageInfo) = info.signingInfo?.apkContentsSigners.orEmpty()
        .map { sha256(it.toByteArray()) }.sorted().joinToString(",")

    private fun validate(service: ServiceInfo, identity: ComponentIdentity): Candidate {
        fun reject(code: CatalogIssue.Code, reason: String) =
            Candidate.Rejected(CatalogIssue(identity.packageName, identity.className, null, null, code, reason))

        if (identity.signerDigest.isEmpty()) {
            return reject(CatalogIssue.Code.UNTRUSTED, "no signing certificate")
        }
        if (!service.exported || service.permission != ContractNames.PERMISSION_BIND_CAPABILITY_SERVICE) {
            return reject(CatalogIssue.Code.PERMISSION_MISMATCH, "the component must be exported and require ${ContractNames.PERMISSION_BIND_CAPABILITY_SERVICE}")
        }
        // Before the descriptor, because a newer one may not be readable here.
        val interfaces = interfacesOf(service.packageName)
            ?: return reject(CatalogIssue.Code.SERVICE_OUTDATED, "no interface versions are declared")
        if (InterfaceVersions.SERVICE.highestCommon(interfaces) == null) {
            val newer = interfaces.min > InterfaceVersions.SERVICE.max
            return reject(
                if (newer) CatalogIssue.Code.RUNTIME_OUTDATED else CatalogIssue.Code.SERVICE_OUTDATED,
                "the Service supports interface $interfaces, this Runtime ${InterfaceVersions.SERVICE}",
            )
        }
        val path = service.metaData?.getString(ContractNames.META_DESCRIPTOR)
            ?: return reject(CatalogIssue.Code.INVALID_DESCRIPTOR, "metadata ${ContractNames.META_DESCRIPTOR} is missing")
        val declaration = try {
            val assets = packages.getResourcesForApplication(service.applicationInfo).assets
            DescriptorParser(files = AssetFiles(assets)).parse(path)
        } catch (e: DescriptorException) {
            return reject(CatalogIssue.Code.INVALID_DESCRIPTOR, e.message!!)
        } catch (e: PackageManager.NameNotFoundException) {
            return reject(CatalogIssue.Code.INVALID_DESCRIPTOR, "the package resources are not readable")
        }
        return Candidate.Valid(CatalogEntry(identity, declaration, trustOf(identity.signerDigest), interfaces))
    }

    /** Null when the application declares none, or something that is not a range. */
    private fun interfacesOf(packageName: String): VersionRange? {
        val metadata = packages.getApplicationInfo(
            packageName, PackageManager.ApplicationInfoFlags.of(PackageManager.GET_META_DATA.toLong()),
        ).metaData ?: return null
        val min = metadata.getInt(ContractNames.META_INTERFACE_MIN)
        val max = metadata.getInt(ContractNames.META_INTERFACE_MAX)
        return if (min in 1..max) VersionRange(min, max) else null
    }

    override fun trustOf(digest: String) = when {
        digest == runtimeSigner -> ServiceTrust.SAME_SIGNER
        trust.contains(digest) -> ServiceTrust.CONFIGURED
        else -> ServiceTrust.USER
    }

    private fun packageInfo(packageName: String): PackageInfo =
        packages.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()))

    private fun identityOf(info: PackageInfo, className: String) = ComponentIdentity(
        packageName = info.packageName,
        className = className,
        uid = info.applicationInfo!!.uid,
        versionCode = info.longVersionCode,
        lastUpdateTime = info.lastUpdateTime,
        signerDigest = digest(info),
    )

    private class AssetFiles(private val assets: AssetManager) : PackageFiles {
        override fun read(path: String, maxBytes: Int): ByteArray? = try {
            assets.open(path).use { input ->
                val bytes = input.readNBytes(maxBytes + 1)
                if (bytes.size > maxBytes) throw DescriptorException("$path exceeds $maxBytes bytes")
                bytes
            }
        } catch (e: FileNotFoundException) {
            null
        } catch (e: IOException) {
            throw DescriptorException("$path is not readable")
        }
    }
}
