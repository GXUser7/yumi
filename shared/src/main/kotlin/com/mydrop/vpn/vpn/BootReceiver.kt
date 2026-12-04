package com.mydrop.vpn.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.mydrop.vpn.MyDropApplication
import com.mydrop.vpn.shared.R
import com.mydrop.vpn.data.ConnectPreflight

/**
 * Raises the tunnel after a reboot, when the user has asked for it.
 *
 * `BOOT_COMPLETED` is one of the broadcasts still allowed to start a foreground service from the
 * background, which is what makes this possible at all — and it is why the work happens here
 * rather than on the app's next launch.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in BOOT_ACTIONS) return

        val container = (context.applicationContext as? MyDropApplication)?.container ?: return
        handleBootConnect(
            autoConnectOnBoot = container.settings.value.autoConnectOnBoot,
            preflight = container.tunnelLauncher::preflightConnect,
            startConnectService = {
                // Start the foreground service synchronously while the BOOT_COMPLETED broadcast
                // still holds its FGS-start exemption. Fastest-server probing and config building
                // then run inside MyDropVpnService after startForeground() is already satisfied.
                runCatching {
                    MyDropVpnService.connect(context, MyDropVpnService.ConnectSource.Boot)
                }
            },
            // Nothing here can show the system consent dialog, and asking for it out of a
            // boot broadcast would be a dialog over whatever the user is actually doing.
            onNeedsConsent = { container.logs.warn(R.string.log_boot_no_permission) },
            onRejected = { reason -> container.logs.warn(R.string.log_boot_rejected, reason) },
        )
    }

    private companion object {
        val BOOT_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            // Some OEM images fast-boot out of a saved state and never send the standard one.
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON",
        )
    }
}

internal enum class BootConnectResult {
    Disabled,
    StartedConnectService,
    NeedsConsent,
    Rejected,
}

internal fun handleBootConnect(
    autoConnectOnBoot: Boolean,
    preflight: () -> ConnectPreflight,
    startConnectService: () -> Result<Unit>,
    onNeedsConsent: () -> Unit,
    onRejected: (String) -> Unit,
): BootConnectResult {
    if (!autoConnectOnBoot) return BootConnectResult.Disabled
    return when (val check = preflight()) {
        ConnectPreflight.Ready -> {
            val started = startConnectService()
            if (started.isSuccess) {
                BootConnectResult.StartedConnectService
            } else {
                val error = started.exceptionOrNull()
                onRejected(error?.message ?: error?.javaClass?.simpleName.orEmpty())
                BootConnectResult.Rejected
            }
        }

        ConnectPreflight.NeedsConsent -> {
            onNeedsConsent()
            BootConnectResult.NeedsConsent
        }

        is ConnectPreflight.Rejected -> {
            onRejected(check.reason)
            BootConnectResult.Rejected
        }
    }
}
