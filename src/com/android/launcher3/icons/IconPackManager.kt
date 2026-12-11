package com.android.launcher3.icons

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.XmlResourceParser
import android.graphics.drawable.Drawable
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import android.util.Log
import com.android.launcher3.LauncherAppState
import com.android.launcher3.LauncherPrefs
import com.android.launcher3.dagger.ApplicationContext
import com.android.launcher3.dagger.LauncherAppComponent
import com.android.launcher3.dagger.LauncherAppSingleton
import com.android.launcher3.util.ComponentKey
import com.android.launcher3.util.DaggerSingletonObject
import com.android.launcher3.util.Executors
import org.xmlpull.v1.XmlPullParser
import javax.inject.Inject

@LauncherAppSingleton
class IconPackManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val prefs: LauncherPrefs,
) {

    data class IconPackInfo(val packageName: String, val label: CharSequence)

    private class IconPack(
        val packageName: String,
        val label: CharSequence,
        val drawables: Map<ComponentName, String>,
        val iconBack: List<String>,
        val iconMask: String?,
        val iconUpon: List<String>,
        val scale: Float,
    )

    private val packageManager: PackageManager = context.packageManager

    @Volatile private var cachedPack: IconPack? = null

    @Volatile private var cachedPackName: String? = null

    private val renderedIcons = HashMap<ComponentKey, BitmapInfo>()

    fun getAvailablePacks(): List<IconPackInfo> {
        val seen = HashSet<String>()
        val packs = ArrayList<IconPackInfo>()
        for (action in PACK_INTENT_ACTIONS) {
            val intent = Intent(action)
            val resolved = packageManager.queryIntentActivities(intent, PackageManager.MATCH_ALL)
            for (info in resolved) {
                val packageName = info.activityInfo.packageName
                if (!seen.add(packageName)) continue
                packs.add(IconPackInfo(packageName, info.loadLabel(packageManager)))
            }
        }
        packs.sortBy { it.label.toString() }
        return packs
    }

    fun getSelectedPackName(): String = prefs.get(LauncherPrefs.ICON_PACK)

    fun getSelectedPack(): IconPack? {
        val packageName = getSelectedPackName()
        if (packageName.isEmpty()) return null
        if (cachedPackName == packageName) return cachedPack
        val pack = loadPack(packageName)
        cachedPackName = packageName
        cachedPack = pack
        return pack
    }

    fun getPackDrawable(component: ComponentName): Drawable? {
        val pack = getSelectedPack() ?: return null
        val drawableName = pack.drawables[component] ?: return null
        return getPackDrawable(pack, drawableName)
    }

    fun getPackBitmap(
        component: ComponentName,
        user: UserHandle,
        iconPool: LauncherIcons.IconPool,
    ): BitmapInfo? {
        val key = ComponentKey(component, user)
        synchronized(renderedIcons) {
            renderedIcons[key]?.let { return it }
        }
        val drawable = getPackDrawable(component) ?: return null
        val bitmap = iconPool.obtain().use { li ->
            li.createBadgedIconBitmap(
                drawable,
                BaseIconFactory.IconOptions().setUser(user),
            )
        }
        synchronized(renderedIcons) {
            renderedIcons[key] = bitmap
        }
        return bitmap
    }

    fun setSelectedPack(packageName: String) {
        prefs.put(LauncherPrefs.ICON_PACK, packageName)
        clearCache()
        refreshIcons()
    }

    fun clearCache() {
        cachedPack = null
        cachedPackName = null
        synchronized(renderedIcons) {
            renderedIcons.clear()
        }
    }

    fun refreshIcons() {
        Executors.MODEL_EXECUTOR.execute {
            val appState = LauncherAppState.getInstance(context)
            val iconCache = appState.iconCache
            val users = context.getSystemService(UserManager::class.java)?.userProfiles
                ?: listOf(Process.myUserHandle())
            val packages = packageManager.getInstalledPackages(0).map { it.packageName }
            for (user in users) {
                for (packageName in packages) {
                    iconCache.updateIconsForPkg(packageName, user)
                }
            }
            appState.model.reloadIfActive("icon-pack-changed")
        }
    }

    private fun getPackDrawable(pack: IconPack, drawableName: String): Drawable? {
        return try {
            val packContext = context.createPackageContext(
                pack.packageName,
                Context.CONTEXT_IGNORE_SECURITY,
            )
            val resources = packContext.resources
            val id = resources.getIdentifier(drawableName, "drawable", pack.packageName)
            if (id == 0) null else resources.getDrawable(id, packContext.theme)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load icon pack drawable $drawableName", e)
            null
        }
    }

    private fun loadPack(packageName: String): IconPack? {
        return try {
            val packContext = context.createPackageContext(
                packageName,
                Context.CONTEXT_IGNORE_SECURITY,
            )
            val resources = packContext.resources
            val label = packageManager.getApplicationLabel(
                packageManager.getApplicationInfo(packageName, 0)
            )
            val drawables = HashMap<ComponentName, String>()
            val iconBack = ArrayList<String>()
            val iconUpon = ArrayList<String>()
            var iconMask: String? = null
            var scale = 1f
            val xmlId = resources.getIdentifier("appfilter", "xml", packageName)
            if (xmlId != 0) {
                val parser = resources.getXml(xmlId)
                var event = parser.eventType
                while (event != XmlPullParser.END_DOCUMENT) {
                    if (event == XmlPullParser.START_TAG) {
                        when (parser.name) {
                            "item" -> {
                                val component = parseComponent(
                                    parser.getAttributeValue(null, "component")
                                )
                                val drawable = parser.getAttributeValue(null, "drawable")
                                if (component != null && drawable != null) {
                                    drawables[component] = drawable
                                }
                            }
                            "iconback" -> collectImageAttrs(parser, iconBack)
                            "iconmask" -> {
                                iconMask = parser.getAttributeValue(null, "img1")
                            }
                            "iconupon" -> collectImageAttrs(parser, iconUpon)
                            "scale" -> {
                                parser.getAttributeValue(null, "factor")
                                    ?.toFloatOrNull()?.let { scale = it }
                            }
                        }
                    }
                    event = parser.next()
                }
            }
            IconPack(packageName, label, drawables, iconBack, iconMask, iconUpon, scale)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load icon pack $packageName", e)
            null
        }
    }

    private fun parseComponent(raw: String?): ComponentName? {
        if (raw == null) return null
        val stripped = raw.removePrefix("ComponentInfo{").removeSuffix("}")
        return ComponentName.unflattenFromString(stripped)
    }

    private fun collectImageAttrs(parser: XmlResourceParser, out: MutableList<String>) {
        for (i in 0 until parser.attributeCount) {
            if (parser.getAttributeName(i).startsWith("img")) {
                out.add(parser.getAttributeValue(i))
            }
        }
    }

    companion object {
        @JvmField val INSTANCE = DaggerSingletonObject(LauncherAppComponent::getIconPackManager)
        const val ACTION_ICON_PACK_ADW = "org.adw.launcher.THEMES"
        const val ACTION_ICON_PACK_NOVA = "com.novalauncher.THEME"
        private val PACK_INTENT_ACTIONS = listOf(ACTION_ICON_PACK_ADW, ACTION_ICON_PACK_NOVA)
        private const val TAG = "Launcher.IconPack"
    }
}
