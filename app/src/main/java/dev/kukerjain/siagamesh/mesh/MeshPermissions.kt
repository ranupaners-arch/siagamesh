package dev.kukerjain.siagamesh.mesh

import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.provider.Settings

/**
 * Izin runtime, berbeda per versi Android.
 *
 * Hanya [radioFor] yang menentukan mesh bisa jalan. Izin notifikasi diminta juga, tapi bila
 * ditolak mesh tetap jalan: SOS masuk tetap membunyikan alarm, hanya tanpa notifikasi.
 */
object MeshPermissions {
    private const val FINE_LOCATION = "android.permission.ACCESS_FINE_LOCATION"
    private const val BLUETOOTH_SCAN = "android.permission.BLUETOOTH_SCAN"
    private const val BLUETOOTH_ADVERTISE = "android.permission.BLUETOOTH_ADVERTISE"
    private const val BLUETOOTH_CONNECT = "android.permission.BLUETOOTH_CONNECT"
    const val POST_NOTIFICATIONS = "android.permission.POST_NOTIFICATIONS"

    /** Izin yang wajib untuk BLE. Murni terhadap [sdkInt] supaya bisa dites di JVM. */
    fun radioFor(sdkInt: Int): List<String> =
        if (sdkInt >= 31) {
            listOf(BLUETOOTH_SCAN, BLUETOOTH_ADVERTISE, BLUETOOTH_CONNECT)
        } else {
            // Android 11 ke bawah: scan BLE mensyaratkan izin lokasi (lokasi tidak dipakai app).
            listOf(FINE_LOCATION)
        }

    /** Semua izin yang diminta saat onboarding: radio + notifikasi (Android 13+). */
    fun requestedFor(sdkInt: Int): List<String> =
        radioFor(sdkInt) + if (sdkInt >= 33) listOf(POST_NOTIFICATIONS) else emptyList()

    fun requested(): List<String> = requestedFor(Build.VERSION.SDK_INT)

    fun missing(context: Context): List<String> = requested().filter { !granted(context, it) }

    fun radioGranted(context: Context): Boolean = radioFor(Build.VERSION.SDK_INT).all { granted(context, it) }

    fun notificationsGranted(context: Context): Boolean =
        Build.VERSION.SDK_INT < 33 || granted(context, POST_NOTIFICATIONS)

    /** Semua yang diminta sudah diberikan. */
    fun allGranted(context: Context): Boolean = missing(context).isEmpty()

    /** Android 11 ke bawah tidak memberi hasil scan BLE bila sakelar Lokasi mati. */
    fun locationServiceRequired(): Boolean = Build.VERSION.SDK_INT <= 30

    @Suppress("DEPRECATION")
    fun locationServiceOn(context: Context): Boolean {
        if (!locationServiceRequired()) return true
        return if (Build.VERSION.SDK_INT >= 28) {
            context.getSystemService(LocationManager::class.java)?.isLocationEnabled ?: false
        } else {
            Settings.Secure.getInt(context.contentResolver, Settings.Secure.LOCATION_MODE, Settings.Secure.LOCATION_MODE_OFF) !=
                Settings.Secure.LOCATION_MODE_OFF
        }
    }

    private fun granted(context: Context, permission: String) =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
}
