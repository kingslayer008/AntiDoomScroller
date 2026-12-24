package com.antidoomscroller.admin

import android.app.admin.DeviceAdminReceiver

/**
 * Admin receiver required for Device Owner provisioning. No callbacks are needed:
 * the enforcement controller uses DevicePolicyManager directly.
 */
class FocusDeviceAdminReceiver : DeviceAdminReceiver()
