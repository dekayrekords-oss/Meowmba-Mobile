package com.example.meowmba.core.routines

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import com.example.meowmba.core.database.MeowmbaDatabase

/** Reconcile enabled alarms after boot, wall-clock/zone changes or explicit alarm-access grant. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!RoutineReschedulePolicy.handles(intent.action)) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val dao = MeowmbaDatabase.getDatabase(context).routineDao()
                RoutineScheduler.scheduleAll(context, RoutineReschedulePolicy.candidates(intent.action, dao.getEnabled()))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                android.util.Log.w("RoutineBootReceiver", "Routine reconciliation failed: ${error.javaClass.simpleName}")
            } finally {
                pending.finish()
            }
        }
    }
}
