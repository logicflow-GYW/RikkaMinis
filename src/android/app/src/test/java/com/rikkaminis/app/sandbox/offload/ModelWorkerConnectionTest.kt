package com.rikkaminis.app.sandbox.offload

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import java.io.File
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelWorkerConnectionTest {
    private class App : ContextWrapper(null) {
        var acceptsBinding = true
        var bindCalls = 0
        var unbindCalls = 0
        var flags = 0
        override fun getApplicationContext(): Context = this
        override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
            bindCalls++
            this.flags = flags
            return acceptsBinding
        }
        override fun unbindService(conn: ServiceConnection) { unbindCalls++ }
    }

    private class Process {
        var alive = true
        val binder = Proxy.newProxyInstance(
            IBinder::class.java.classLoader, arrayOf(IBinder::class.java),
        ) { _, method, _ ->
            check(method.name == "isBinderAlive") { "Unexpected Binder IPC: $method" }
            alive
        } as IBinder
    }

    private val app = App()
    private val connection = ModelWorkerConnection(app, File("run-test"))

    @Test fun staleHeartbeatCannotCancelALiveForegroundOrBackgroundWorker() {
        val process = Process()
        connection.bind()
        connection.onServiceConnected(null, process.binder)
        assertEquals(ModelWorkerConnection.Liveness.ALIVE, connection.liveness)
        assertFalse(connection.confirmsDeath(staleBeat = true, terminalPresent = false))
        // A real process exit remains detectable even before Main delivers a callback.
        process.alive = false
        assertTrue(connection.confirmsDeath(staleBeat = true, terminalPresent = false))
        assertFalse(connection.confirmsDeath(staleBeat = false, terminalPresent = false))
        assertFalse(connection.confirmsDeath(staleBeat = true, terminalPresent = true))
        connection.close()
    }

    @Test fun missingOrRejectedBindingIsUnknownInsteadOfProofOfDeath() {
        app.acceptsBinding = false
        connection.bind()
        assertEquals(ModelWorkerConnection.Liveness.UNKNOWN, connection.liveness)
        assertFalse(connection.confirmsDeath(staleBeat = true, terminalPresent = false))
        connection.close()
        assertEquals(1, app.unbindCalls)
    }

    @Test fun replacementProcessCannotReviveTheOlderRunsConnection() {
        connection.bind()
        connection.onServiceConnected(null, Process().binder)
        connection.onServiceDisconnected(null)
        connection.onServiceConnected(null, Process().binder)
        assertEquals(ModelWorkerConnection.Liveness.DEAD, connection.liveness)
        assertTrue(connection.confirmsDeath(staleBeat = true, terminalPresent = false))
        connection.close()
    }

    @Test fun bindingPreservesClientImportanceWithoutStartingOrRestartingAWorker() {
        connection.bind()
        connection.bind()
        assertEquals(1, app.bindCalls)
        assertTrue(app.flags and Context.BIND_IMPORTANT != 0)
        assertEquals(0, app.flags and Context.BIND_AUTO_CREATE)
        connection.close()
        connection.close()
        assertEquals(1, app.unbindCalls)
        connection.bind()
        connection.onServiceConnected(null, Process().binder)
        connection.onServiceDisconnected(null)
        assertEquals(1, app.bindCalls)
        assertEquals(ModelWorkerConnection.Liveness.UNKNOWN, connection.liveness)
    }
}
