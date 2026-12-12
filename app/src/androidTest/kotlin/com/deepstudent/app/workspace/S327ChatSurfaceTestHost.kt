package com.deepstudent.app.workspace

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal class S327ChatSurfaceTestHost {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val lifecycle = ActivityLifecycleMonitorRegistry.getInstance()
    private val main = Handler(Looper.getMainLooper())
    private val launchId = UUID.randomUUID().toString()
    private val resumed = CompletableFuture<Unit>()
    private val callback = ActivityLifecycleCallback { activity, stage ->
        if (stage == Stage.RESUMED && owns(activity)) resumed.complete(Unit)
    }
    private var listening = false
    private var startedAtMs = 0L

    fun start() {
        val packageName = instrumentation.targetContext.packageName
        check(packageName == PACKAGE_NAME) { "S3.27 fake host requires the isolated target package $PACKAGE_NAME" }
        startedAtMs = SystemClock.elapsedRealtime()
        lifecycle.addLifecycleCallback(callback)
        listening = true
        startByShell(packageName)
        resumed.await("RESUMED", RESUME_TIMEOUT_SECONDS)
    }

    fun setContent(content: @Composable () -> Unit) {
        val mounted = onMain("mount") {
            val activity = lifecycle.getActivitiesInStage(Stage.RESUMED)
                .singleOrNull { owns(it) && !it.isFinishing && !it.isDestroyed } as? ComponentActivity
                ?: return@onMain false
            activity.setContent(content = content)
            true
        }
        check(mounted) { "S3.27 fake host mount requires one owned RESUMED Activity" }
        val elapsedMs = SystemClock.elapsedRealtime() - startedAtMs
        Log.i("DstuS327", "stage=fake_host.mount result=ok elapsedMs=$elapsedMs correlationId=$launchId")
    }

    fun close() {
        if (!listening) return
        try {
            onMain("close", cancelOnTimeout = false) {
                Stage.values().filterNot { it == Stage.DESTROYED }
                    .flatMap(lifecycle::getActivitiesInStage)
                    .filter { owns(it) && !it.isFinishing && !it.isDestroyed }
                    .forEach { it.finish() }
            }
        } finally {
            lifecycle.removeLifecycleCallback(callback)
            listening = false
        }
    }

    private fun startByShell(packageName: String) {
        val command = "am start -W --user 0 --activity-clear-task -n " +
            "$packageName/${ComponentActivity::class.java.name} --es $HOST_ID_EXTRA $launchId"
        val pipe = AtomicReference<ParcelFileDescriptor>()
        val cancelled = AtomicBoolean()
        val response = FutureTask {
            val descriptor = instrumentation.uiAutomation.executeShellCommand(command)
            pipe.set(descriptor)
            try {
                ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().useLines { lines ->
                    !cancelled.get() && lines.fold(false) { ok, line -> ok || line.trim() == "Status: ok" }
                }
            } finally {
                pipe.set(null)
            }
        }
        Thread(response, "s327-shell-start").apply { isDaemon = true }.start()
        val statusOk = try {
            response.await("shell launch/status", SHELL_TIMEOUT_SECONDS)
        } finally {
            cancelled.set(true)
            if (response.cancel(true)) runCatching { pipe.getAndSet(null)?.close() }
        }
        check(statusOk) { "S3.27 fake host shell did not report successful launch status" }
    }

    private fun owns(activity: Activity): Boolean = activity.javaClass == ComponentActivity::class.java &&
        activity.packageName == PACKAGE_NAME && activity.intent?.getStringExtra(HOST_ID_EXTRA) == launchId

    private fun <T> onMain(phase: String, cancelOnTimeout: Boolean = true, action: () -> T): T {
        val task = FutureTask<T> { action() }
        check(main.post(task)) { "S3.27 fake host $phase rejected by main looper" }
        return try {
            task.await("$phase on main", MAIN_TIMEOUT_SECONDS)
        } finally {
            if (cancelOnTimeout) task.cancel(false)
        }
    }

    private fun <T> Future<T>.await(phase: String, seconds: Long): T = try {
        get(seconds, TimeUnit.SECONDS)
    } catch (_: TimeoutException) {
        throw AssertionError("S3.27 fake host $phase timed out after ${seconds}s")
    } catch (_: InterruptedException) {
        throw InterruptedException("S3.27 fake host $phase interrupted")
    } catch (failure: ExecutionException) {
        throw AssertionError("S3.27 fake host $phase failed (${failure.cause?.javaClass?.simpleName})")
    }

    private companion object {
        const val PACKAGE_NAME = "com.deepstudent.app.s2device"
        const val HOST_ID_EXTRA = "com.deepstudent.app.workspace.s327.hostId"
        const val SHELL_TIMEOUT_SECONDS = 9L
        const val RESUME_TIMEOUT_SECONDS = 15L
        const val MAIN_TIMEOUT_SECONDS = 8L
    }
}
