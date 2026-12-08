package com.nicitaacom.androidgsm

import android.os.IBinder

/**
 * outreach-tool Dialer plan-09 task 67 - the SIM PIN nobody types. ITelephony.supplyPinReportResultForSubscriber needs
 * MODIFY_PHONE_STATE, which no normal build of AndroidGSM gets - but Android grants every permission to uid 0, so
 * SimPinEntry runs this class as root, the same way as RootBluetooth:
 *   su -c "CLASSPATH=<base.apk> app_process /system/bin com.nicitaacom.androidgsm.RootSim attempts <subId>"
 *   su -c "CLASSPATH=<base.apk> app_process /system/bin com.nicitaacom.androidgsm.RootSim unlock <subId> <pin>"
 * "attempts" sends an empty PIN - the way Android's own SIM PIN screen reads the tries left, no try used.
 * Prints "result=<code> attempts=<tries left>": code 0 = unlocked, 1 = wrong PIN (PhoneConstants.PIN_RESULT_*)
 */
object RootSim {
    @JvmStatic
    fun main(args: Array<String>) {
        val action = args.getOrNull(0)
        val subId = args.getOrNull(1)?.toIntOrNull()
        val pin = if (action == "attempts") "" else args.getOrNull(2)
        if (subId == null || pin == null || (action != "attempts" && action != "unlock")) {
            println("usage: attempts <subId> | unlock <subId> <pin>")
            return
        }
        val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
            .invoke(null, "phone") as? IBinder
        if (binder == null) {
            println("no phone service")
            return
        }
        val telephony = Class.forName("com.android.internal.telephony.ITelephony\$Stub")
            .getMethod("asInterface", IBinder::class.java).invoke(null, binder)
        val result = telephony.javaClass
            .getMethod("supplyPinReportResultForSubscriber", Int::class.javaPrimitiveType, String::class.java)
            .invoke(telephony, subId, pin) as IntArray
        println("result=${result[0]} attempts=${result[1]}")
    }
}
