package ai.musecharm.flip

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Start the gadget after a reboot or an app update, so it runs 24/7 without a touch. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        GadgetService.start(context, GadgetService.ACTION_SHOW_UI)
    }
}
