package dev.kukerjain.siagamesh.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.TextView
import dev.kukerjain.siagamesh.R
import java.util.Locale

/**
 * Panduan agar sistem dan pabrikan HP tidak mematikan SiagaMesh di latar.
 * Xiaomi, Oppo, realme, Vivo, Infinix, dan Tecno dikenal mematikan app yang tidak sedang dibuka
 * (lihat dontkillmyapp.com); tanpa langkah ini SOS orang lain bisa tidak diterima saat layar mati.
 */
class BatteryGuideActivity : Activity() {

    private enum class Brand(val heading: Int, val steps: Int) {
        XIAOMI(R.string.brand_xiaomi, R.string.steps_xiaomi),
        OPPO(R.string.brand_oppo, R.string.steps_oppo),
        VIVO(R.string.brand_vivo, R.string.steps_vivo),
        TRANSSION(R.string.brand_transsion, R.string.steps_transsion),
        SAMSUNG(R.string.brand_samsung, R.string.steps_samsung),
        HUAWEI(R.string.brand_huawei, R.string.steps_huawei),
        OTHER(R.string.brand_other, R.string.steps_other),
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_battery_guide)
        findViewById<View>(R.id.root).applySystemBarPadding()

        val brand = detect()
        findViewById<TextView>(R.id.brand_heading).setText(brand.heading)
        findViewById<TextView>(R.id.brand_steps).setText(brand.steps)
        findViewById<TextView>(R.id.other_steps).text = Brand.entries
            .filter { it != brand && it != Brand.OTHER }
            .joinToString("\n\n") { getString(it.heading) + "\n" + getString(it.steps) }

        findViewById<Button>(R.id.battery_allow).setOnClickListener { requestIgnoreOptimizations() }
        findViewById<Button>(R.id.battery_app_info).setOnClickListener {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
        }
    }

    override fun onResume() {
        super.onResume()
        val ignoring = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        val status = findViewById<TextView>(R.id.battery_status)
        status.setText(if (ignoring) R.string.battery_ok else R.string.battery_not_ok)
        status.setCompoundDrawablesRelativeWithIntrinsicBounds(
            if (ignoring) R.drawable.ic_check else R.drawable.ic_warning, 0, 0, 0,
        )
        findViewById<View>(R.id.battery_allow).visibility = if (ignoring) View.GONE else View.VISIBLE
    }

    /** APK dibagikan lewat GitHub Releases, bukan Play, jadi dialog langsung ini boleh dipakai. */
    @SuppressLint("BatteryLife")
    private fun requestIgnoreOptimizations() {
        try {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.fromParts("package", packageName, null)),
            )
        } catch (e: RuntimeException) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun detect(): Brand {
        val m = (Build.MANUFACTURER + " " + Build.BRAND).lowercase(Locale.ROOT)
        return when {
            listOf("xiaomi", "redmi", "poco").any { it in m } -> Brand.XIAOMI
            listOf("oppo", "realme", "oneplus").any { it in m } -> Brand.OPPO
            listOf("vivo", "iqoo").any { it in m } -> Brand.VIVO
            listOf("infinix", "tecno", "itel").any { it in m } -> Brand.TRANSSION
            "samsung" in m -> Brand.SAMSUNG
            listOf("huawei", "honor").any { it in m } -> Brand.HUAWEI
            else -> Brand.OTHER
        }
    }
}
