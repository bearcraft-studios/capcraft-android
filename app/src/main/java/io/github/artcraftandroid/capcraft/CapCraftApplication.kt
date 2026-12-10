package io.github.artcraftandroid.capcraft

import android.app.Application
import android.content.ComponentCallbacks2
import io.github.artcraftandroid.capcraft.core.init
import io.github.artcraftandroid.capcraft.core.trimMemory
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch

class CapCraftApplication : Application() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** The engine, started once per process on a background thread. */
    val engine: Deferred<Result<Unit>> by lazy {
        scope.async {
            runCatching {
                File(cacheDir, "exports").mkdirs()
                io.github.artcraftandroid.capcraft.core.EngineEnv.appContext = applicationContext
                io.github.artcraftandroid.capcraft.core.RiveEngine.ensureInitialized(applicationContext)
                init(filesDir.absolutePath, cacheDir.absolutePath)
                io.github.artcraftandroid.capcraft.core.SampleProjectBuilder.ensureInitialDemoProject()
                engineLoaded = true
            }
        }
    }

    @Volatile
    private var engineLoaded = false

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE && engineLoaded) {
            scope.launch { runCatching { trimMemory(level) } }
        }
    }
}
