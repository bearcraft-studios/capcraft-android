package io.github.artcraftandroid.capcraft.core

import android.util.Log
import org.json.JSONObject

/**
 * Pintu ke mesin Rust (`libconcat_android.so`, dari `src/crates/concat-android`).
 *
 * Library dimuat di blok `init` dan semua kegagalan ditelan: ABI belum ada,
 * library tidak ada, atau nomor ABI tidak cocok. Dalam kasus itu [available]
 * bernilai false dan pemanggil memakai implementasi Kotlin (fallback), jadi
 * aplikasi tidak pernah crash karena `.so` tidak tersedia.
 *
 * Setiap fitur native baru ditambah dengan: export JNI di lib.rs, deklarasi
 * `external` di sini, dan cek [supports] di `MediaTools.kt` sebelum dipakai.
 */
object NativeRustBridge {
    private const val TAG = "NativeRustBridge"
    private const val LIB = "concat_android"

    /** Harus sama dengan `BRIDGE_ABI` di lib.rs. */
    private const val EXPECTED_ABI = 1

    /** True bila library termuat dan nomor ABI-nya cocok. */
    @Volatile
    var available: Boolean = false
        private set

    @Volatile
    private var capabilities: JSONObject? = null

    init {
        available = try {
            System.loadLibrary(LIB)
            nativeAbi() == EXPECTED_ABI
        } catch (_: UnsatisfiedLinkError) {
            false
        } catch (t: Throwable) {
            Log.w(TAG, "native bridge gagal dimuat", t)
            false
        }
        if (available) {
            try {
                nativeInitLogging()
                capabilities = nativeCapabilities()?.let { JSONObject(it) }
            } catch (t: Throwable) {
                Log.w(TAG, "native bridge tidak bisa dibaca", t)
                available = false
            }
        }
    }

    /** Versi library native, atau null bila tidak tersedia. */
    fun version(): String? =
        if (available) try { nativeVersion() } catch (_: Throwable) { null } else null

    /** True bila build native memuat fitur ini: "vision", "speech", "media" atau "text". */
    fun supports(feature: String): Boolean =
        available && capabilities?.optBoolean(feature, false) == true

    // Private agar nama JNI tidak dimangle Kotlin (internal akan dimangle).
    @JvmStatic private external fun nativeAbi(): Int
    @JvmStatic private external fun nativeVersion(): String?
    @JvmStatic private external fun nativeCapabilities(): String?
    @JvmStatic private external fun nativeInitLogging()
}
