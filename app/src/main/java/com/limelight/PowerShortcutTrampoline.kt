package com.limelight

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.widget.Toast

import com.limelight.computers.ComputerManagerService
import com.limelight.nvstream.http.ComputerDetails
import com.limelight.nvstream.http.PairingManager
import com.limelight.nvstream.wol.WakeOnLanSender
import com.limelight.ui.ThemedActivity
import com.limelight.utils.ServerHelper
import com.limelight.utils.SpinnerDialog

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

import java.io.IOException

/**
 * 主机电源快捷方式的执行入口：桌面图标只带一个 uuid 和一个动作，
 * 这里负责等主机状态就绪后发 WOL 或睡眠指令，做完即退出。
 */
object HostPowerShortcut {
    const val ACTION_WAKE = "wake"
    const val ACTION_SLEEP = "sleep"

    const val EXTRA_ACTION = "com.limelight.extra.HOST_POWER_ACTION"

    fun shortcutId(computer: ComputerDetails, action: String): String =
        (computer.uuid ?: "") + "_power_" + action

    fun createIntent(context: Context, computer: ComputerDetails, action: String): Intent {
        return Intent(context, PowerShortcutTrampoline::class.java).apply {
            putExtra(AppView.NAME_EXTRA, computer.name)
            putExtra(AppView.UUID_EXTRA, computer.uuid)
            putExtra(EXTRA_ACTION, action)
            this.action = Intent.ACTION_DEFAULT
        }
    }
}

class PowerShortcutTrampoline : ThemedActivity() {
    private var uuidString: String? = null
    private var powerAction: String? = null

    private var managerBinder: ComputerManagerService.ComputerManagerBinder? = null

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val serviceConnection: ServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(className: ComponentName, binder: IBinder) {
            val localBinder = binder as ComputerManagerService.ComputerManagerBinder

            uiScope.launch {
                withContext(Dispatchers.IO) {
                    localBinder.waitForReady()
                }
                managerBinder = localBinder

                val uuid = uuidString
                val computer = if (uuid != null) awaitResolvedHost(localBinder, uuid) else null
                if (uuid == null || computer == null) {
                    showToast(R.string.scut_pc_not_found)
                    finishNow()
                    return@launch
                }

                when (powerAction) {
                    HostPowerShortcut.ACTION_WAKE -> handleWake(localBinder, computer)
                    HostPowerShortcut.ACTION_SLEEP -> handleSleep(localBinder, computer)
                    else -> finishNow()
                }
            }
        }

        override fun onServiceDisconnected(className: ComponentName) {
            managerBinder = null
        }
    }

    /**
     * 快捷方式启动时主机状态可能还是 UNKNOWN，先催一次探测再动手，
     * 避免“主机明明在线却发了唤醒包”或“在线却报没有可用地址”。
     */
    private suspend fun awaitResolvedHost(
        binder: ComputerManagerService.ComputerManagerBinder,
        uuid: String
    ): ComputerDetails? {
        var details = binder.getComputer(uuid) ?: return null
        if (details.state != ComputerDetails.State.UNKNOWN) {
            return details
        }

        binder.invalidateStateForComputer(uuid)
        binder.startPolling()

        val deadline = SystemClock.elapsedRealtime() + STATE_REFRESH_TIMEOUT_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            delay(STATE_REFRESH_POLL_MS)
            details = binder.getComputer(uuid) ?: return null
            if (details.state != ComputerDetails.State.UNKNOWN) {
                return details
            }
        }

        return details
    }

    private fun handleWake(
        binder: ComputerManagerService.ComputerManagerBinder,
        computer: ComputerDetails
    ) {
        if (computer.state == ComputerDetails.State.ONLINE) {
            showToast(R.string.wol_pc_online)
            finishNow()
            return
        }
        if (computer.macAddress == null) {
            showToast(R.string.wol_no_mac)
            finishNow()
            return
        }

        uiScope.launch {
            val messageRes = withContext(Dispatchers.IO) {
                try {
                    WakeOnLanSender.sendWolPacket(computer)
                    computer.uuid?.let { binder.invalidateStateForComputer(it) }
                    R.string.wol_waking_msg
                } catch (e: IOException) {
                    e.printStackTrace()
                    R.string.wol_fail
                }
            }
            showToast(messageRes)
            finishNow()
        }
    }

    private fun handleSleep(
        binder: ComputerManagerService.ComputerManagerBinder,
        computer: ComputerDetails
    ) {
        if (computer.state != ComputerDetails.State.ONLINE) {
            showToast(R.string.error_pc_offline)
            finishNow()
            return
        }
        if (computer.pairState != PairingManager.PairState.PAIRED) {
            showToast(R.string.scut_not_paired)
            finishNow()
            return
        }

        ServerHelper.pcSleep(this, computer, binder, Runnable { runOnUiThread { finishNow() } })
    }

    private fun showToast(messageRes: Int) {
        Toast.makeText(applicationContext, messageRes, Toast.LENGTH_LONG).show()
    }

    private fun finishNow() {
        SpinnerDialog.closeDialogs(this)
        if (!isFinishing) {
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 只弹进度窗，不要铺一层主题背景色
        window?.setBackgroundDrawableResource(android.R.color.transparent)

        uuidString = intent.getStringExtra(AppView.UUID_EXTRA)
        powerAction = intent.getStringExtra(HostPowerShortcut.EXTRA_ACTION)

        val action = powerAction
        if (uuidString.isNullOrEmpty() || (action != HostPowerShortcut.ACTION_WAKE && action != HostPowerShortcut.ACTION_SLEEP)) {
            finishNow()
            return
        }

        SpinnerDialog.displayDialog(
            this,
            getString(R.string.power_shortcut_running_title),
            getString(
                if (action == HostPowerShortcut.ACTION_WAKE) R.string.wol_waking_pc
                else R.string.pcview_menu_sleep_sending,
                intent.getStringExtra(AppView.NAME_EXTRA).orEmpty()
            ),
            true
        )

        bindService(
            Intent(this, ComputerManagerService::class.java),
            serviceConnection,
            BIND_AUTO_CREATE
        )
    }

    override fun onStop() {
        super.onStop()

        uiScope.cancel()
        SpinnerDialog.closeDialogs(this)

        if (managerBinder != null) {
            unbindService(serviceConnection)
            managerBinder = null
        }

        finish()
    }

    private companion object {
        const val STATE_REFRESH_TIMEOUT_MS = 5_000L
        const val STATE_REFRESH_POLL_MS = 200L
    }
}
