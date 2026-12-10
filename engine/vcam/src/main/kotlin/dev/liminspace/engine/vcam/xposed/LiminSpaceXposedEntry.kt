package dev.liminspace.engine.vcam.xposed

import android.util.Log
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.callbacks.XC_LoadPackage

/**
 * LSPosed entry point.
 *
 * The module is deliberately conservative about its scope: only third-party
 * apps that actually declare CAMERA get the hooks, and every hook checks the
 * `liminspace.vcam.enabled` property before touching the camera pipeline. If
 * the user disables the avatar, camera apps behave exactly as stock.
 */
class LiminSpaceXposedEntry : IXposedHookLoadPackage {

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        val packageName = lpparam.packageName ?: return
        if (packageName == "android" || packageName == "system" ||
            packageName == "dev.liminspace.app" ||
            packageName == "limin.space.app" ||
            packageName == "limin.space.app.debug"
        ) {
            return
        }
        val appInfo = lpparam.appInfo ?: return
        // Skip the framework and very low uids. Third-party camera apps are
        // exactly the ones we want; LSPosed scope narrows this further.
        if (appInfo.uid < 1000) return

        try {
            CameraHooks.install(lpparam.classLoader)
            Log.i("LiminSpaceVcam", "Camera hooks loaded in ${lpparam.processName}")
        } catch (t: Throwable) {
            XposedBridge.log("[LiminSpace] camera hooks failed in $packageName: ${t.message}")
        }
    }
}
