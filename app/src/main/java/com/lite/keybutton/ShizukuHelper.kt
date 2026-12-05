/*
 * 作者：sky言午
 */

package com.lite.keybutton

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import rikka.shizuku.Shizuku

/**
 * Shizuku 状态助手：安装检测、连接检测、授权申请与结果回调。
 *
 * Shizuku 为第三方系统权限工具（GitHub: RikkaApps/Shizuku），
 * 需用户预先安装 Shizuku 应用并通过 adb 激活，本应用仅调用其 API 完成按键注入。
 */
object ShizukuHelper {

    private const val TAG = "ShizukuHelper"
    private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"

    /** 授权请求码（结果回调中用于区分请求来源） */
    const val REQ_PERMISSION = 1001

    /** Shizuku 应用是否已安装 */
    fun isShizukuInstalled(ctx: Context): Boolean = try {
        ctx.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
        true
    } catch (t: Throwable) {
        false
    }

    /** Shizuku 服务是否已连接（Binder 已送达本应用进程） */
    fun isAlive(): Boolean = try {
        Shizuku.pingBinder()
    } catch (t: Throwable) {
        false
    }

    /** 本应用是否已获得 Shizuku 授权 */
    fun hasPermission(): Boolean = try {
        Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (t: Throwable) {
        false
    }

    /** 是否为 Shizuku 旧版本（旧版不支持部分 API） */
    fun isPreV11(): Boolean = try {
        Shizuku.isPreV11()
    } catch (t: Throwable) {
        true
    }

    /**
     * 发起授权申请。注意：Shizuku 13.x 的 requestPermission 依赖已建立的 Binder，
     * 若 Binder 未送达会抛异常（返回 false），调用方可据此提示用户重开应用。
     */
    fun requestPermission(): Boolean {
        return try {
            Shizuku.requestPermission(REQ_PERMISSION)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "requestPermission 失败（Binder 可能未送达）", t)
            false
        }
    }

    /** 注册授权结果回调 */
    fun addPermissionResultListener(l: Shizuku.OnRequestPermissionResultListener) {
        try {
            Shizuku.addRequestPermissionResultListener(l)
        } catch (_: Throwable) {
        }
    }

    fun removePermissionResultListener(l: Shizuku.OnRequestPermissionResultListener) {
        try {
            Shizuku.removeRequestPermissionResultListener(l)
        } catch (_: Throwable) {
        }
    }
}
