package com.darsh.autoswitch

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings

/**
 * Some phone makers stop apps in the background, or don't let them start after a restart, whatever
 * Android's own battery setting says. Apps can't read or change those switches, so this only says
 * where they are and opens the page.
 */
class PhoneMaker private constructor(val name: String, val steps: String, private vararg val pages: Pair<String, String>) {

    /** Opens the maker's own page, or else AutoSwitch's page in Settings. False if neither opened. */
    fun open(ctx: Context): Boolean {
        val own = pages.map { (pkg, page) -> Intent().setComponent(ComponentName(pkg, page)) }
        val app = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}"))
        // The names of these pages change between versions, and some are closed to other apps.
        return (own + app).any { runCatching { ctx.startActivity(it) }.isSuccess }
    }

    companion object {
        /** The maker of this phone, if it's one that does this. */
        val current: PhoneMaker? by lazy { of(Build.BRAND) ?: of(Build.MANUFACTURER) }

        private fun of(brand: String): PhoneMaker? = when (brand.lowercase()) {
            "vivo", "iqoo" -> PhoneMaker(
                if (brand.equals("iqoo", true)) "iQOO" else "Vivo",
                "Turn on Autostart for AutoSwitch. Then in Settings, Battery, allow it under background power consumption.",
                "com.vivo.permissionmanager" to "com.vivo.permissionmanager.activity.BgStartUpManagerActivity",
                "com.iqoo.secure" to "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager",
            )
            "oneplus", "oppo", "realme" -> PhoneMaker(
                when (brand.lowercase()) { "oneplus" -> "OnePlus"; "oppo" -> "OPPO"; else -> "realme" },
                "Open Battery usage on the next page. Turn on \"Allow background activity\" and \"Allow auto launch\".",
            )
            "xiaomi", "redmi", "poco" -> PhoneMaker(
                when (brand.lowercase()) { "xiaomi" -> "Xiaomi"; "redmi" -> "Redmi"; else -> "POCO" },
                "Turn on Autostart for AutoSwitch.",
                "com.miui.securitycenter" to "com.miui.permcenter.autostart.AutoStartManagementActivity",
            )
            else -> null
        }
    }
}
