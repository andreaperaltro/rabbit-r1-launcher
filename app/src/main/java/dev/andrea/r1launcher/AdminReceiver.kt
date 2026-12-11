package dev.andrea.r1launcher

import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.IntentFilter
import android.content.Intent

/**
 * Device owner receiver for kiosk mode. Set with:
 *   adb shell dpm set-device-owner dev.andrea.r1launcher/.AdminReceiver
 * Remove with (possible because the app is testOnly):
 *   adb shell dpm remove-active-admin dev.andrea.r1launcher/.AdminReceiver
 */
class AdminReceiver : DeviceAdminReceiver() {
    companion object {
        fun component(ctx: Context) = ComponentName(ctx, AdminReceiver::class.java)

        fun isOwner(ctx: Context): Boolean =
            ctx.getSystemService(DevicePolicyManager::class.java).isDeviceOwnerApp(ctx.packageName)

        /** Kiosk policies: only our app, no status bar, no lock screen, we are always home. */
        fun applyKioskPolicies(ctx: Context) {
            if (!isOwner(ctx)) return
            val dpm = ctx.getSystemService(DevicePolicyManager::class.java)
            val admin = component(ctx)
            dpm.setLockTaskPackages(admin, arrayOf(ctx.packageName))
            dpm.setLockTaskFeatures(admin, DevicePolicyManager.LOCK_TASK_FEATURE_NONE)
            dpm.setStatusBarDisabled(admin, true)
            dpm.setKeyguardDisabled(admin, true)
            val home = IntentFilter(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                addCategory(Intent.CATEGORY_DEFAULT)
            }
            dpm.addPersistentPreferredActivity(admin, home, ComponentName(ctx, MainActivity::class.java))
        }

        /** Undoes the policies above (used by the hidden developer exit). */
        fun releaseKioskPolicies(ctx: Context) {
            if (!isOwner(ctx)) return
            val dpm = ctx.getSystemService(DevicePolicyManager::class.java)
            val admin = component(ctx)
            dpm.setStatusBarDisabled(admin, false)
            dpm.setKeyguardDisabled(admin, false)
        }
    }

    override fun onEnabled(context: Context, intent: Intent) {
        applyKioskPolicies(context)
    }
}
