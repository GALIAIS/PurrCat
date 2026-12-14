package com.galiais.agent.engine

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.ConnectivityManager
import android.os.BatteryManager
import android.os.Build
import android.os.PersistableBundle
import android.os.PowerManager
import com.galiais.agent.GaliaisApplication
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal fun deviceBlock(context: Context, plan: MaintenancePlan): String? {
    val battery = context.getSystemService(BatteryManager::class.java)
    val plugged = battery.isCharging
    val network = context.getSystemService(ConnectivityManager::class.java)
    return when {
        plan.charging && !plugged -> "等待充电"
        !plugged && battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) in 0..15 -> "电量不足"
        plan.unmetered && (network.activeNetwork == null || network.isActiveNetworkMetered) -> "等待非计费网络"
        Build.VERSION.SDK_INT >= 29 && context.getSystemService(PowerManager::class.java)
            .currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE -> "等待设备降温"
        context.filesDir.usableSpace < 128L * 1024 * 1024 -> "存储空间不足"
        else -> null
    }
}

/** At most four outstanding wakeups, one for each set of constraints. No polling service. */
internal object MaintenanceJobs {
    private const val BASE = 0x5341470
    private fun bucket(p: MaintenancePlan) = (if (p.charging) 1 else 0) + (if (p.unmetered) 2 else 0)

    fun schedule(context: Context, states: List<MaintenanceState>) {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        val now = System.currentTimeMillis()
        val groups = states.filter { it.active(now) }.groupBy { bucket(it.plan) }
        for (group in 0..3) {
            val id = BASE + group
            val existing = scheduler.getPendingJob(id)
            val due = groups[group]?.minOfOrNull { minOf(it.plan.expires, it.nextWake(now)) }
            if (due == null) {
                if (existing != null) scheduler.cancel(id)
                continue
            }
            if (existing?.extras?.getLong("due") == due) continue
            val request = JobInfo.Builder(id, ComponentName(context, MaintenanceJobService::class.java))
                .setExtras(PersistableBundle().apply { putLong("due", due) })
                .setPersisted(true).setMinimumLatency((due - now).coerceAtLeast(1_000))
                .setRequiresBatteryNotLow(true).setRequiresStorageNotLow(true)
                .setRequiresCharging(group and 1 == 1)
                .setRequiredNetworkType(if (group and 2 == 2) JobInfo.NETWORK_TYPE_UNMETERED else JobInfo.NETWORK_TYPE_NONE)
            check(scheduler.schedule(request.build()) == JobScheduler.RESULT_SUCCESS) { "系统未接受维护计划" }
        }
    }
}

class MaintenanceJobService : JobService() {
    private val work = mutableMapOf<Int, Job>()
    override fun onStartJob(params: JobParameters): Boolean {
        val repo = (application as GaliaisApplication).conversations
        work[params.jobId] = repo.scope.launch(start = kotlinx.coroutines.CoroutineStart.DEFAULT) {
            kotlinx.coroutines.yield()
            try {
                repo.maintenance.runDue("系统调度")
                work.remove(params.jobId)
                jobFinished(params, false)
                repo.maintenance.schedule()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                work.remove(params.jobId)
                jobFinished(params, true)
            }
        }
        return true
    }
    override fun onStopJob(params: JobParameters): Boolean {
        work.remove(params.jobId)?.cancel()
        return true
    }
    override fun onDestroy() {
        work.values.toList().forEach { it.cancel() }
        work.clear()
        super.onDestroy()
    }
}
