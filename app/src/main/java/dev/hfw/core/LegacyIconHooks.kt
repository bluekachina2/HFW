package dev.hfw.core

import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.LauncherActivityInfo
import android.content.pm.PackageItemInfo
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.util.LruCache
import dev.hfw.Identity

/** Process-local icon hooks for API 26-33. Installed only in packages explicitly selected in the module scope. */
internal object LegacyIconHooks {
    private val bitmaps by lazy { LruCache<String, Bitmap>(48) } // lazy: no Android classes in unit tests
    private const val USER_NULL = -10_000

    fun install(classLoader: ClassLoader, backend: HookBackend, packageName: String = ""): Boolean {
        var launcherHook = false
        var packageHook = false
        val launcherInfo = backend.findClassIfExists("android.content.pm.LauncherActivityInfo", classLoader)
        if (launcherInfo != null) {
            launcherHook = runCatching {
                backend.findAndHookMethod(launcherInfo, "getIcon", Integer.TYPE, callback = object : HookCallback() {
                    override fun before(param: HookParam) {
                        try {
                            val app = (param.thisObject as? LauncherActivityInfo)?.applicationInfo ?: return
                            drawableFor(app)?.let { param.result = it }
                        } catch (_: Throwable) {
                            // A legacy consumer must always retain its original icon on a failed lookup.
                        }
                    }
                }) != null
            }.onFailure { backend.log("Unable to hook LauncherActivityInfo.getIcon", it) }.getOrDefault(false)
        }
        val packageManager = backend.findClassIfExists("android.app.ApplicationPackageManager", classLoader)
        if (packageManager != null) {
            packageHook = runCatching {
                backend.findAndHookMethod(
                    packageManager,
                    "loadUnbadgedItemIcon",
                    PackageItemInfo::class.java,
                    ApplicationInfo::class.java,
                    callback = object : HookCallback() {
                        override fun before(param: HookParam) {
                            try {
                                val item = param.args.getOrNull(0) as? PackageItemInfo ?: return
                                if (backend.getIntField(item, "showUserIcon") != USER_NULL) return
                                if (item !is ApplicationInfo && item !is ActivityInfo) return
                                val app = param.args.getOrNull(1) as? ApplicationInfo
                                    ?: item as? ApplicationInfo
                                    ?: (item as? ActivityInfo)?.applicationInfo
                                    ?: return
                                if (item.packageName != app.packageName) return
                                drawableFor(app)?.let { param.result = it }
                            } catch (_: Throwable) {
                                // Hidden API differences or a provider failure must not break package-manager callers.
                            }
                        }
                    },
                ) != null
            }.onFailure { backend.log("Unable to hook ApplicationPackageManager.loadUnbadgedItemIcon", it) }.getOrDefault(false)
        }
        var drawableHook = false
        if (packageManager != null) {
            drawableHook = runCatching {
                backend.findAndHookMethod(
                    packageManager,
                    "getDrawable",
                    String::class.java,
                    Integer.TYPE,
                    ApplicationInfo::class.java,
                    callback = object : HookCallback() {
                        override fun before(param: HookParam) {
                            try {
                                val app = param.args.getOrNull(2) as? ApplicationInfo ?: return
                                if (app.metaData?.containsKey(Identity.ICON_META_KEY) != true) return
                                val resid = param.args.getOrNull(1) as? Int ?: return
                                val name = param.args.getOrNull(0) as? String
                                if (resid == 0 || (name != null && name != app.packageName)) return
                                val pm = param.thisObject as? android.content.pm.PackageManager
                                if (resid != app.icon && !isIconResource(pm, app, resid)) return
                                drawableFor(app)?.let { param.result = it }
                            } catch (_: Throwable) {
                                // Keep the original drawable on any failure.
                            }
                        }
                    },
                ) != null
            }.onFailure { backend.log("Unable to hook ApplicationPackageManager.getDrawable", it) }.getOrDefault(false)
        }
        val settingsRefresh = packageName == "com.android.settings" && runCatching {
            backend.findAndHookMethod(
                android.app.Activity::class.java,
                "onWindowFocusChanged",
                Boolean::class.javaPrimitiveType!!,
                callback = object : HookCallback() {
                    override fun after(param: HookParam) {
                        val activity = param.thisObject as? android.app.Activity ?: return
                        val focused = param.args.getOrNull(0) as? Boolean == true
                        if (!focused || !LegacySettingsRefresh.consume(activity.javaClass.name, activity.intent?.action)) return
                        activity.runOnUiThread {
                            if (!activity.isFinishing && !activity.isDestroyed) activity.recreate()
                        }
                    }
                },
            ) != null
        }.onFailure { backend.log("Unable to hook Settings App info refresh", it) }.getOrDefault(false)
        if ((launcherHook || packageHook || drawableHook) && packageName != "com.android.settings") {
            runCatching { LegacyIconRepository.ensureHeartbeat() }
        }
        return launcherHook || packageHook || drawableHook || settingsRefresh
    }

    /** getDrawable also serves other resources: only a mipmap or an ic_launcher* entry counts as an app icon. */
    private fun isIconResource(pm: android.content.pm.PackageManager?, app: ApplicationInfo, resid: Int): Boolean = runCatching {
        val res = pm?.getResourcesForApplication(app)
        res?.getResourceTypeName(resid) == "mipmap" || res?.getResourceEntryName(resid)?.startsWith("ic_launcher") == true
    }.getOrDefault(false)

    /** The picture [NameHooks] attached to this ApplicationInfo, or null to keep the app's own icon. */
    private fun drawableFor(app: ApplicationInfo): Drawable? {
        val meta = app.metaData ?: return null
        val bytes = meta.getByteArray(Identity.ICON_META_KEY) ?: return null
        val key = "${app.packageName}:${app.uid}:${meta.getLong(Identity.ICON_REV_META_KEY, 0L)}:${bytes.size}"
        val bitmap = bitmaps.get(key)
            ?: BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                ?.also { it.density = Bitmap.DENSITY_NONE; bitmaps.put(key, it) }
            ?: return null
        return BitmapDrawable(Resources.getSystem(), bitmap)
    }
}
