package dev.hfw.core

import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import dev.hfw.Identity
import dev.hfw.state.Overlay
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * system_server side of custom icons on Android 8.0 - 13 (everything below the FabricatedOverlay path of [IconOverlays]).
 *
 * There is no runtime resource overlay to lean on here, so the icon travels with the app's own ApplicationInfo instead:
 * [NameHooks] adds the PNG bytes of the active icon rule to the *copy* of the ApplicationInfo it already makes for custom
 * names, under [Identity.ICON_META_KEY]. Every process that asks the package manager for that app gets the bytes along with
 * it, and [LegacyIconHooks] (loaded into the launcher / Settings / ... through the module scope) draws them instead of the
 * app's own icon. No file is ever read by another process, so SELinux has nothing to say about it.
 *
 * The PNGs live in the same `icons/` directory the overlay path uses and are written by [IconOverlays.apply].
 */
internal object LegacyIcons {
    /** Below this the module keeps using FabricatedOverlays. */
    const val OVERLAY_SDK = 34

    /** Android 8.0 (the lower bound of libxposed API 101) up to, not including, the overlay path. */
    val active: Boolean get() = Build.VERSION.SDK_INT in 26 until OVERLAY_SDK

    /** One ApplicationInfo travels over Binder many times; keep each payload well below the 1 MB transaction limit. */
    const val MAX_PAYLOAD_BYTES = 180_000

    private class Entry(val stamp: Long, val length: Long, val bytes: ByteArray)

    private val cache = ConcurrentHashMap<String, Entry>()

    /**
     * Re-encodes a manager icon as a flat PNG small enough to ride inside ApplicationInfo. The layer data of a layered
     * icon is dropped here; the app keeps its own full-quality copy. Null when the picture cannot be read.
     */
    fun shrink(png: ByteArray): ByteArray? {
        val source = BitmapFactory.decodeByteArray(png, 0, png.size) ?: return null
        for (max in intArrayOf(192, 144, 96)) {
            val scale = minOf(1f, max.toFloat() / maxOf(source.width, source.height))
            val width = maxOf(1, (source.width * scale).toInt())
            val height = maxOf(1, (source.height * scale).toInt())
            val scaled = Bitmap.createScaledBitmap(source, width, height, true)
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.PNG, 100, out)
            if (out.size() <= MAX_PAYLOAD_BYTES) return out.toByteArray()
        }
        return null
    }

    fun iconFile(pkg: String, scopedUserId: Int?): File =
        File(File(StateStore.dir, "icons"), if (scopedUserId != null) "${scopedUserId}_$pkg.png" else "$pkg.png")

    /** Forgets what was read from disk (a rule was removed, or the module was wiped). */
    fun evict(pkg: String, scopedUserId: Int?) {
        cache.remove(iconFile(pkg, scopedUserId).path)
    }

    fun clear() = cache.clear()

    /** Returns the file's bytes, re-reading only when it changed on disk. Null when missing, empty or too large. */
    private fun read(file: File): ByteArray? {
        val stamp = file.lastModified()
        val length = file.length()
        if (stamp == 0L || length <= 0L || length > MAX_PAYLOAD_BYTES) {
            cache.remove(file.path)
            return null
        }
        cache[file.path]?.let { if (it.stamp == stamp && it.length == length) return it.bytes }
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        cache[file.path] = Entry(stamp, length, bytes)
        return bytes
    }

    /** The icon bytes and the revision they belong to for [pkg] in [userId]; null when the app has no (usable) custom icon. */
    fun payload(pkg: String, userId: Int): Pair<ByteArray, Long>? {
        val snap = StateStore.snapshot
        val rule = snap.iconRuleOf(pkg, userId) ?: return null
        // overlayRev/overlayStatus are written by IconOverlays.apply *after* the file is in place: the client may only
        // ever see a revision whose bytes are already on disk, otherwise it would cache the old picture under the new one.
        if (rule.iconRev <= 0L || rule.overlayRev <= 0L || rule.overlayStatus != Overlay.OK) return null
        val scoped = if (snap.icons[userId]?.containsKey(pkg) == true) userId else null
        val bytes = read(iconFile(pkg, scoped)) ?: return null
        return bytes to rule.overlayRev
    }

    /** Puts [payload] into [target]'s metaData (a fresh Bundle: the original may be shared with cached objects). */
    fun attach(target: ApplicationInfo, payload: Pair<ByteArray, Long>) {
        val meta = Bundle()
        target.metaData?.let { meta.putAll(it) }
        meta.putByteArray(Identity.ICON_META_KEY, payload.first)
        meta.putLong(Identity.ICON_REV_META_KEY, payload.second)
        target.metaData = meta
    }
}
