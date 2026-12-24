package com.antidoomscroller.enforcement

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import com.antidoomscroller.admin.FocusDeviceAdminReceiver

/**
 * Strong-enforcement path. When AntiDoomscroller is provisioned as Device Owner, limited
 * packages are suspended at their limit and un-suspended by a partner grant or daily reset.
 * Without Device Owner the app falls back to the accessibility overlay blocker.
 */
object DeviceOwnerManager {
    fun isDeviceOwner(context: Context): Boolean = try {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        dpm.isDeviceOwnerApp(context.packageName)
    } catch (_: Exception) {
        false
    }

    fun admin(context: Context): ComponentName =
        ComponentName(context.applicationContext, FocusDeviceAdminReceiver::class.java)

    fun setSuspended(context: Context, packageName: String, suspended: Boolean): Boolean {
        if (!isDeviceOwner(context)) return false
        return try {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            dpm.setPackagesSuspended(admin(context), arrayOf(packageName), suspended)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun setUninstallBlocked(context: Context, blocked: Boolean) {
        if (!isDeviceOwner(context)) return
        try {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            dpm.setUninstallBlocked(admin(context), context.packageName, blocked)
        } catch (_: Exception) {
            // Not fatal: the protection heartbeat still reports the engine state.
        }
    }

    fun clearDeviceOwner(context: Context): Boolean {
        if (!isDeviceOwner(context)) return false
        return try {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            dpm.clearDeviceOwnerApp(context.packageName)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun provisioningCommand(): String =
        "adb shell dpm set-device-owner com.antidoomscroller/com.antidoomscroller.admin.FocusDeviceAdminReceiver"
}
