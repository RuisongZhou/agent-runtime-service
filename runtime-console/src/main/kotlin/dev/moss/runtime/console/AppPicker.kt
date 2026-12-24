package dev.moss.runtime.console

import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Process
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.Toast
import dev.moss.runtime.contract.ContractNames
import dev.moss.runtime.contract.sha256

internal fun installedApps(packages: PackageManager): List<AppChoice> {
    val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    return packages.queryIntentActivities(launcher, PackageManager.ResolveInfoFlags.of(0))
        .map { it.activityInfo.packageName }.distinct().mapNotNull { name ->
            runCatching {
                val info = packages.getPackageInfo(name, PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()))
                val app = info.applicationInfo ?: return@mapNotNull null
                if (!Process.isApplicationUid(app.uid) || app.uid == Process.myUid() || name == ContractNames.RUNTIME_PACKAGE) return@mapNotNull null
                if (info.sharedUserId != null || packages.getPackagesForUid(app.uid)?.singleOrNull() != name) return@mapNotNull null
                val signer = info.signingInfo?.apkContentsSigners?.singleOrNull() ?: return@mapNotNull null
                val label = app.loadLabel(packages).toString().take(64).filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }
                AppChoice(name, app.uid, sha256(signer.toByteArray()), label.ifBlank { name })
            }.getOrNull()
        }.sortedWith(compareBy({ it.label.lowercase() }, { it.packageName }))
}

internal fun ConsoleActivity.pickApp(apps: List<AppChoice>, select: (AppChoice) -> Unit): AlertDialog? {
    if (apps.isEmpty()) {
        Toast.makeText(this, "没有可添加的应用。请选择有桌面入口、独立 UID 和单一签名的应用。", Toast.LENGTH_LONG).show()
        return null
    }
    val search = EditText(this).apply {
        hint = "搜索应用名或包名"
        setSingleLine()
    }
    val list = ListView(this)
    val rows = ArrayAdapter<String>(this, android.R.layout.simple_list_item_1)
    list.adapter = rows
    var shown = apps
    fun filter(query: String) {
        shown = apps.filter { it.label.contains(query, true) || it.packageName.contains(query, true) }
        rows.clear()
        rows.addAll(shown.map { it.label + "\n" + it.packageName })
    }
    filter("")
    search.addTextChangedListener(object : android.text.TextWatcher {
        override fun afterTextChanged(text: android.text.Editable?) = filter(text.toString().trim())
        override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) = Unit
    })
    val content = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(8), dp(16), 0)
        addView(search)
        addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
    }
    val dialog = AlertDialog.Builder(this).setTitle("添加受信应用").setView(content).setNegativeButton("取消", null).show()
    list.setOnItemClickListener { _, _, index, _ ->
        val app = shown[index]
        dialog.dismiss()
        select(app)
    }
    return dialog
}
