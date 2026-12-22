package dev.moss.runtime.android

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.AssetManager
import dev.moss.runtime.catalog.Candidate
import dev.moss.runtime.catalog.CatalogEntry
import dev.moss.runtime.catalog.CatalogIssue
import dev.moss.runtime.catalog.ComponentIdentity
import dev.moss.runtime.catalog.PackageScanner
import dev.moss.runtime.contract.ContractNames
import dev.moss.runtime.contract.ContractVersion
import dev.moss.runtime.contract.DescriptorException
import dev.moss.runtime.contract.DescriptorParser
import dev.moss.runtime.contract.PackageFiles
import dev.moss.runtime.contract.sha256
import java.io.FileNotFoundException
import java.io.IOException

/** Finds Services by the shared action and reads their declarations from the APK. Starts no process. */
class InstalledPackageScanner(private val context: Context, private val trust: SignerTrust) : PackageScanner {
    private val packages: PackageManager = context.packageManager

    /** Validated results of the previous scan, so a full rescan only reads what changed. */
    private var known = emptyMap<ComponentIdentity, Candidate>()

    override fun scanAll(): List<Candidate> {
        val fresh = LinkedHashMap<ComponentIdentity, Candidate>()
        val result = query(null).mapNotNull { scan(it, fresh) }
        known = fresh
        return result
    }

    override fun scanPackage(packageName: String): List<Candidate> = query(packageName).mapNotNull { scan(it, null) }

    override fun isCurrent(identity: ComponentIdentity): Boolean = try {
        // Fails when the component is disabled or gone.
        packages.getServiceInfo(ComponentName(identity.packageName, identity.className), PackageManager.ComponentInfoFlags.of(0))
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
            Intent(ContractNames.ACTION_AGENT_SERVICE).setPackage(packageName),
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
        val candidate = known[identity] ?: validate(service, identity)
        fresh?.put(identity, candidate)
        return candidate
    }

    private fun validate(service: ServiceInfo, identity: ComponentIdentity): Candidate {
        fun reject(code: CatalogIssue.Code, reason: String, serviceId: String? = null) =
            Candidate.Rejected(CatalogIssue(identity.packageName, identity.className, serviceId, null, code, reason))

        if (!trust.isTrusted(identity.packageName)) {
            return reject(CatalogIssue.Code.UNTRUSTED, "the signer is not trusted")
        }
        if (!service.exported || service.permission != ContractNames.PERMISSION_BIND_AGENT_SERVICE) {
            return reject(CatalogIssue.Code.PERMISSION_MISMATCH, "the component must be exported and require ${ContractNames.PERMISSION_BIND_AGENT_SERVICE}")
        }
        val path = service.metaData?.getString(ContractNames.META_DESCRIPTOR)
            ?: return reject(CatalogIssue.Code.INVALID_DESCRIPTOR, "metadata ${ContractNames.META_DESCRIPTOR} is missing")
        val declaration = try {
            val assets = packages.getResourcesForApplication(service.applicationInfo).assets
            DescriptorParser(AssetFiles(assets)).parse(path)
        } catch (e: DescriptorException) {
            return reject(CatalogIssue.Code.INVALID_DESCRIPTOR, e.message!!)
        } catch (e: PackageManager.NameNotFoundException) {
            return reject(CatalogIssue.Code.INVALID_DESCRIPTOR, "the package resources are not readable")
        }
        if (ContractVersion.negotiateSpi(declaration.spiVersion) == null) {
            return reject(
                CatalogIssue.Code.UNSUPPORTED_SPI,
                "SPI ${declaration.spiVersion} is not compatible with ${ContractVersion.SPI}", declaration.serviceId,
            )
        }
        return Candidate.Valid(CatalogEntry(identity, declaration))
    }

    private fun packageInfo(packageName: String): PackageInfo =
        packages.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()))

    private fun identityOf(info: PackageInfo, className: String) = ComponentIdentity(
        packageName = info.packageName,
        className = className,
        uid = info.applicationInfo!!.uid,
        versionCode = info.longVersionCode,
        lastUpdateTime = info.lastUpdateTime,
        signerDigest = info.signingInfo?.apkContentsSigners.orEmpty().map { sha256(it.toByteArray()) }.sorted().joinToString(","),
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

/**
 * Trust by publisher, never by package name: the signer of the Runtime itself, or a certificate the
 * deployment manages. New Services from a trusted publisher need no change here.
 */
class SignerTrust(private val context: Context, managedDigests: Collection<String>) {
    private val managed = managedDigests.map { digest ->
        digest.replace(":", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }

    fun isTrusted(packageName: String): Boolean {
        val packages = context.packageManager
        return packages.checkSignatures(context.packageName, packageName) == PackageManager.SIGNATURE_MATCH ||
            managed.any { packages.hasSigningCertificate(packageName, it, PackageManager.CERT_INPUT_SHA256) }
    }
}
