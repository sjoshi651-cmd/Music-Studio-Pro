package com.musicstudiopro

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.*
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import java.util.concurrent.atomic.AtomicLong

/** One user-started operation at a time. No audio or filenames leave the device. */
internal object ProcessingProgress {
    internal class Estimate(private val started:Long) {
        private var phase=""
        private var firstAt=started
        private var firstDone=0L
        private var done=0L
        private var total=0L
        private var updated=started
        @Synchronized fun update(label:String,completed:Long,maximum:Long,now:Long) {
            val bounded=if(maximum>0) completed.coerceIn(0,maximum) else 0L
            if(label!=phase || maximum!=total || bounded<done) {
                phase=label;firstAt=now;firstDone=bounded
            }
            done=bounded;total=maximum;updated=now
        }
        @Synchronized fun snapshot(now:Long):String {
            val elapsed=(now-started).coerceAtLeast(0)
            val delta=done-firstDone
            val measured=updated-firstAt
            val remaining=if(total>0 && done<total && delta>0 && measured>=1000)
                ((total-done).toDouble()*measured/delta).coerceAtMost(7.0*24*3600*1000).toLong()
                else null
            val percent=if(total>0) " — "+(done.toDouble()/total*100).toInt()+"%" else ""
            val eta=if(remaining!=null) "Estimated remaining (current phase): "+format(remaining)
                else if(total>0 && done==total) "Remaining: finalizing…"
                else "Estimated remaining: calculating…"
            return phase+percent+"\nElapsed: "+format(elapsed)+" · "+eta
        }
        private fun format(ms:Long):String {
            val sec=(ms+999)/1000
            return if(sec>=3600) "${sec/3600}h ${sec%3600/60}m ${sec%60}s" else "${sec/60}m ${sec%60}s"
        }
    }
    internal data class Task(val id:Long,val label:String,val estimate:Estimate,val activityClass:String,
        @Volatile var job:Job?=null,@Volatile var warning:String?=null)
    private val next=AtomicLong()
    @Volatile internal var current:Task?=null
        private set

    fun report(phase:String,done:Long=0,total:Long=0) {
        current?.estimate?.update(phase,done,total,SystemClock.elapsedRealtime())
    }

    /** Called from a visible Activity. lifecycleScope survives screen off/onStop.
     * Activity destruction still cancels the operation; never hold stale Activity views forever. */
    fun launch(activity:Activity,scope:CoroutineScope,label:String,onText:(String)->Unit,
        block:suspend CoroutineScope.()->Unit):Job {
        check(Looper.myLooper()==Looper.getMainLooper())
        val app=activity.applicationContext
        val now=SystemClock.elapsedRealtime()
        val task=Task(next.incrementAndGet(),label,Estimate(now),activity.javaClass.name)
        // A follow-up UI operation may be started while its predecessor is publishing results.
        task.estimate.update(label,0,0,now)
        current=task
        try {
            ContextCompat.startForegroundService(app,Intent(app,ProcessingForegroundService::class.java)
                .putExtra("task",task.id))
        } catch(e:Exception) {
            task.warning="Background protection unavailable: "+(e.message ?: "Android restriction")
        }
        val handler=Handler(Looper.getMainLooper())
        val tick=object:Runnable {
            override fun run() {
                if(current!==task) return
                onText(task.estimate.snapshot(SystemClock.elapsedRealtime())+
                    (task.warning?.let { "\n"+it } ?: ""))
                handler.postDelayed(this,1000)
            }
        }
        tick.run()
        val job=scope.launch(start=CoroutineStart.LAZY) {
            try {
                if(!label.startsWith("BS-RoFormer SW")) withContext(Dispatchers.IO) { SwSessionPool.clear() }
                block()
            }
            finally {
                if(current===task) {
                    current=null
                    handler.removeCallbacks(tick)
                    onText("")
                }
            }
        }
        task.job=job
        job.invokeOnCompletion {
            handler.post {
                if(current===task) {
                    current=null;handler.removeCallbacks(tick)
                    onText("")
                }
            }
        }
        job.start()
        return job
    }
}

class ProcessingForegroundService:Service() {
    companion object {
        @Volatile internal var protectedTaskId:Long=0L
            private set
    }
    private val handler=Handler(Looper.getMainLooper())
    private var lock:PowerManager.WakeLock?=null
    private var activeId=0L
    private val channel="offline-processing"
    private val notificationId=405
    private val refresh=object:Runnable {
        override fun run() {
            val task=ProcessingProgress.current
            if(task==null) { stopSelf();return }
            activeId=task.id
            getSystemService(NotificationManager::class.java).notify(notificationId,notification(task))
            handler.postDelayed(this,2000)
        }
    }
    private fun notification(task:ProcessingProgress.Task?):Notification {
        val screen=runCatching { Class.forName(task?.activityClass ?: MainActivity::class.java.name) }
            .getOrDefault(MainActivity::class.java)
        val open=Intent(this,screen).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pending=PendingIntent.getActivity(this,0,open,PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val message=task?.estimate?.snapshot(SystemClock.elapsedRealtime()) ?: "Finishing processing"
        return Notification.Builder(this,channel).setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Music Studio Pro — "+(task?.label ?: "Processing"))
            .setContentText(message.replace('\n',' ')).setStyle(Notification.BigTextStyle().bigText(message))
            .setOnlyAlertOnce(true).setOngoing(true).setContentIntent(pending).build()
    }
    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(channel,"Offline processing",NotificationManager.IMPORTANCE_LOW))
    }
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
        val task=ProcessingProgress.current
        // Promote immediately even if a very short operation already finished.
        val type=if(Build.VERSION.SDK_INT>=35 && task?.label?.let { it.startsWith("BS-RoFormer") || it.startsWith("Other Separation") || it.startsWith("Drums Separation") || it.startsWith("Audio to MIDI") || it.startsWith("Identify") || it.startsWith("Inspect") || it.startsWith("Rendering") || it.startsWith("Preparing selected-stem") }==true)
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        try {
            startForeground(notificationId,notification(task),type)
            if(task==null) { stopSelf(startId);return START_NOT_STICKY }
            activeId=task.id
            if(lock?.isHeld!=true) {
                lock=getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"MusicStudioPro:Processing").apply {
                    setReferenceCounted(false);acquire(6L*60*60*1000)
                }
            }
            protectedTaskId=task.id
            handler.removeCallbacks(refresh);handler.post(refresh)
        } catch(e:Exception) {
            task?.warning="Background protection unavailable: "+(e.message ?: "Android restriction")
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }
    override fun onTimeout(startId:Int,fgsType:Int) {
        ProcessingProgress.current?.takeIf { it.id==activeId }?.let {
            it.warning="Android background time limit reached. Processing cancelled."
            it.job?.cancel(CancellationException("Android foreground-service time limit"))
        }
        stopSelf(startId)
    }
    override fun onDestroy() {
        handler.removeCallbacks(refresh)
        protectedTaskId=0L
        lock?.let { if(it.isHeld) it.release() };lock=null
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
    override fun onBind(intent:Intent?):IBinder?=null
}
