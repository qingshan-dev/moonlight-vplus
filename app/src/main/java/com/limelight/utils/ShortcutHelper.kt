package com.limelight.utils

import android.annotation.TargetApi
import android.app.Activity
import android.content.ComponentName
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Build
import android.os.Looper
import android.graphics.drawable.Icon
import android.util.Log
import com.limelight.HostPowerShortcut
import com.limelight.PcView
import com.limelight.R
import com.limelight.nvstream.http.ComputerDetails
import com.limelight.nvstream.http.NvApp
import java.util.Collections
import java.util.LinkedList

class ShortcutHelper(private val context: Activity) {

    private val sm: ShortcutManager? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1) {
        context.getSystemService(ShortcutManager::class.java)
    } else {
        null
    }
    private val launcherComponent = ComponentName(context, PcView::class.java)
    private val tvChannelHelper = TvChannelHelper(context)

    init {
        // Repair during UI initialization, serialized with delete/unpair actions.
        // The background helper used for stream usage reporting must not migrate.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1 &&
            Looper.myLooper() == Looper.getMainLooper()) {
            migrateLauncherShortcuts()
        }
    }

    @TargetApi(Build.VERSION_CODES.N_MR1)
    private fun migrateLauncherShortcuts() {
        try {
            val shortcuts = getAllShortcuts().distinctBy { it.id }.filter { !it.isImmutable }
            val updates = shortcuts.filter { it.activity != launcherComponent }.map {
                ShortcutInfo.Builder(context, it.id).setActivity(launcherComponent).build()
            }
            // A later UI initialization retries rate-limited or failed updates.
            if (updates.isNotEmpty() && !sm!!.updateShortcuts(updates)) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                // Android preserves the original reason on repeated disableShortcuts().
                // Our explicit disables add a message; leave those records disabled.
                val restoreIds = shortcuts.filter {
                    it.disabledReason == ShortcutInfo.DISABLED_REASON_APP_CHANGED &&
                        it.disabledMessage.isNullOrEmpty()
                }.map { it.id }
                if (restoreIds.isNotEmpty()) sm!!.enableShortcuts(restoreIds)
            }
        } catch (e: RuntimeException) {
            Log.w("ShortcutHelper", "Unable to migrate launcher shortcuts", e)
        }
    }

    @TargetApi(Build.VERSION_CODES.N_MR1)
    private fun reapShortcutsForDynamicAdd() {
        val dynamicShortcuts = sm!!.dynamicShortcuts.toMutableList()
        while (dynamicShortcuts.isNotEmpty() && dynamicShortcuts.size >= sm.maxShortcutCountPerActivity) {
            var maxRankShortcut = dynamicShortcuts[0]
            for (scut in dynamicShortcuts) {
                if (maxRankShortcut.rank < scut.rank) {
                    maxRankShortcut = scut
                }
            }
            sm.removeDynamicShortcuts(Collections.singletonList(maxRankShortcut.id))
        }
    }

    @TargetApi(Build.VERSION_CODES.N_MR1)
    private fun getAllShortcuts(): List<ShortcutInfo> {
        val list = LinkedList<ShortcutInfo>()
        list.addAll(sm!!.dynamicShortcuts)
        list.addAll(sm.pinnedShortcuts)
        return list
    }

    @TargetApi(Build.VERSION_CODES.N_MR1)
    private fun getInfoForId(id: String): ShortcutInfo? {
        return getAllShortcuts().firstOrNull { it.id == id }
    }

    @TargetApi(Build.VERSION_CODES.N_MR1)
    private fun isExistingDynamicShortcut(id: String): Boolean {
        return sm!!.dynamicShortcuts.any { it.id == id }
    }

    fun reportComputerShortcutUsed(computer: ComputerDetails) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1) {
            if (getInfoForId(computer.uuid!!) != null) {
                sm!!.reportShortcutUsed(computer.uuid!!)
            }
        }
    }

    fun reportGameLaunched(computer: ComputerDetails, app: NvApp) {
        tvChannelHelper.createTvChannel(computer)
        tvChannelHelper.addGameToChannel(computer, app)
    }

    fun createAppViewShortcut(computer: ComputerDetails, forceAdd: Boolean, newlyPaired: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1) {
            val sinfo = ShortcutInfo.Builder(context, computer.uuid!!)
                .setActivity(launcherComponent)
                .setIntent(ServerHelper.createPcShortcutIntent(context, computer))
                .setShortLabel(computer.name!!)
                .setLongLabel(computer.name!!)
                .setIcon(Icon.createWithResource(context, R.mipmap.ic_pc_scut))
                .build()

            val existingSinfo = getInfoForId(computer.uuid!!)
            if (existingSinfo != null) {
                sm!!.updateShortcuts(Collections.singletonList(sinfo))
                sm.enableShortcuts(Collections.singletonList(computer.uuid!!))
                // 重新配对/回到在线后，之前因解绑被禁用的电源快捷方式也该恢复
                val powerIds = listOf(
                    HostPowerShortcut.shortcutId(computer, HostPowerShortcut.ACTION_WAKE),
                    HostPowerShortcut.shortcutId(computer, HostPowerShortcut.ACTION_SLEEP)
                ).filter { getInfoForId(it) != null }
                if (powerIds.isNotEmpty()) {
                    sm.enableShortcuts(powerIds)
                }
            }

            if (!isExistingDynamicShortcut(computer.uuid!!)) {
                if (forceAdd) {
                    reapShortcutsForDynamicAdd()
                }

                if (sm!!.dynamicShortcuts.size < sm.maxShortcutCountPerActivity) {
                    sm.addDynamicShortcuts(Collections.singletonList(sinfo))
                }
            }
        }

        if (newlyPaired) {
            tvChannelHelper.createTvChannel(computer)
            tvChannelHelper.requestChannelOnHomeScreen(computer)
        }
    }

    fun createAppViewShortcutForOnlineHost(details: ComputerDetails) {
        createAppViewShortcut(details, forceAdd = false, newlyPaired = false)
    }

    private fun getShortcutIdForGame(computer: ComputerDetails, app: NvApp): String {
        return computer.uuid!! + app.appId
    }

    @TargetApi(Build.VERSION_CODES.O)
    fun createPinnedGameShortcut(computer: ComputerDetails, app: NvApp, iconBits: Bitmap?): Boolean {
        if (sm!!.isRequestPinShortcutSupported) {
            val appIcon = if (iconBits != null) {
                val adaptiveSquare = prepareAdaptiveSquareBitmap(iconBits)
                Icon.createWithAdaptiveBitmap(adaptiveSquare)
            } else {
                Icon.createWithResource(context, R.mipmap.ic_pc_scut)
            }

            val sInfo = ShortcutInfo.Builder(context, getShortcutIdForGame(computer, app))
                .setActivity(launcherComponent)
                .setIntent(ServerHelper.createAppShortcutIntent(context, computer, app))
                .setShortLabel(app.appName + " (" + computer.name!! + ")")
                .setIcon(appIcon)
                .build()

            return sm.requestPinShortcut(sInfo, null)
        }
        return false
    }

    /**
     * 为某台主机的主电源动作（唤醒 / 睡眠）请求一个桌面图标。
     * 快捷方式 id 以主机 uuid 开头，删机/解绑时会被 [disableComputerShortcut] 一并禁用。
     */
    @TargetApi(Build.VERSION_CODES.O)
    fun createPinnedPowerShortcut(computer: ComputerDetails, powerAction: String): Boolean {
        val shortcutManager = sm ?: return false
        if (computer.uuid.isNullOrEmpty() || !shortcutManager.isRequestPinShortcutSupported) {
            return false
        }

        val hostName = computer.name.orEmpty()
        val isWake = powerAction == HostPowerShortcut.ACTION_WAKE
        val actionLabel = context.getString(
            if (isWake) R.string.power_shortcut_wake_action else R.string.power_shortcut_sleep_action
        )
        val iconRes = if (isWake) R.mipmap.ic_scut_wake else R.mipmap.ic_scut_sleep

        val sInfo = ShortcutInfo.Builder(context, HostPowerShortcut.shortcutId(computer, powerAction))
            .setActivity(launcherComponent)
            .setIntent(HostPowerShortcut.createIntent(context, computer, powerAction))
            .setShortLabel(actionLabel)
            .setLongLabel(context.getString(R.string.power_shortcut_long_label, actionLabel, hostName))
            .setIcon(Icon.createWithResource(context, iconRes))
            .build()

        return shortcutManager.requestPinShortcut(sInfo, null)
    }

    fun disableComputerShortcut(computer: ComputerDetails, reason: CharSequence) {
        tvChannelHelper.deleteChannel(computer)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1) {
            if (getInfoForId(computer.uuid!!) != null) {
                sm!!.disableShortcuts(Collections.singletonList(computer.uuid!!), reason)
            }

            val shortcuts = getAllShortcuts()
            val appShortcutIds = LinkedList<String>()
            for (info in shortcuts) {
                if (info.id.startsWith(computer.uuid!!)) {
                    appShortcutIds.add(info.id)
                }
            }
            sm!!.disableShortcuts(appShortcutIds, reason)
        }
    }

    fun disableAppShortcut(computer: ComputerDetails, app: NvApp, reason: CharSequence) {
        tvChannelHelper.deleteProgram(computer, app)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1) {
            val id = getShortcutIdForGame(computer, app)
            if (getInfoForId(id) != null) {
                sm!!.disableShortcuts(Collections.singletonList(id), reason)
            }
        }
    }

    fun enableAppShortcut(computer: ComputerDetails, app: NvApp) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1) {
            val id = getShortcutIdForGame(computer, app)
            if (getInfoForId(id) != null) {
                sm!!.enableShortcuts(Collections.singletonList(id))
            }
        }
    }

    companion object {
        private fun prepareAdaptiveSquareBitmap(source: Bitmap?): Bitmap? {
            if (source == null) return null

            var src = source
            var srcWidth = src.width
            var srcHeight = src.height
            if (srcWidth <= 0 || srcHeight <= 0) return src

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && src.config == Bitmap.Config.HARDWARE) {
                val softwareCopy = src.copy(Bitmap.Config.ARGB_8888, false)
                if (softwareCopy != null) {
                    src = softwareCopy
                    srcWidth = src.width
                    srcHeight = src.height
                } else {
                    return src
                }
            }

            val side = maxOf(srcWidth, srcHeight)
            val output = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(output)

            val scale = maxOf(side.toFloat() / srcWidth, side.toFloat() / srcHeight)

            val scaledWidth = Math.round(srcWidth * scale)
            val scaledHeight = Math.round(srcHeight * scale)

            val srcLeft = (scaledWidth - side) / 2
            val srcTop = (scaledHeight - side) / 2

            var actualSrcLeft = Math.round(srcLeft / scale)
            var actualSrcTop = Math.round(srcTop / scale)
            var actualSrcRight = Math.round((srcLeft + side) / scale)
            var actualSrcBottom = Math.round((srcTop + side) / scale)

            actualSrcLeft = maxOf(0, actualSrcLeft)
            actualSrcTop = maxOf(0, actualSrcTop)
            actualSrcRight = minOf(srcWidth, actualSrcRight)
            actualSrcBottom = minOf(srcHeight, actualSrcBottom)

            val srcRect = Rect(actualSrcLeft, actualSrcTop, actualSrcRight, actualSrcBottom)
            val dstRect = Rect(0, 0, side, side)
            canvas.drawBitmap(src, srcRect, dstRect, null)

            return output
        }
    }
}
