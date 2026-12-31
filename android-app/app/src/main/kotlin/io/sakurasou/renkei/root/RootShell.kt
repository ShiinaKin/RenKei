package io.sakurasou.renkei.root

import io.sakurasou.renkei.module.IoDispatcher
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

data class RootCommandResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean = false,
) {
    val isSuccess: Boolean
        get() = !timedOut && exitCode == 0
}

interface RootShell {
    suspend fun execute(
        script: String,
        timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
    ): RootCommandResult

    companion object {
        const val DEFAULT_TIMEOUT_MILLIS = 10_000L
    }
}

@Singleton
class SuRootShell
@Inject
constructor(
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : RootShell {
    override suspend fun execute(
        script: String,
        timeoutMillis: Long,
    ): RootCommandResult =
        withContext(ioDispatcher) {
            val process =
                try {
                    ProcessBuilder(SU_BINARY).start()
                } catch (error: IOException) {
                    return@withContext RootCommandResult(
                        exitCode = PROCESS_START_ERROR_CODE,
                        stdout = "",
                        stderr = error.message.orEmpty(),
                    )
                }

            runProcess(process, script, timeoutMillis)
        }

    private suspend fun runProcess(
        process: Process,
        script: String,
        timeoutMillis: Long,
    ): RootCommandResult =
        coroutineScope {
            val stdoutDeferred =
                async(ioDispatcher) {
                    runCatching { process.inputStream.bufferedReader().use { it.readText() } }
                        .getOrDefault("")
                }
            val stderrDeferred =
                async(ioDispatcher) {
                    runCatching { process.errorStream.bufferedReader().use { it.readText() } }
                        .getOrDefault("")
                }

            try {
                writeScriptToStdin(process, script)
                val finished = process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)
                if (!finished) {
                    process.destroyForcibly()
                    val stdout = withTimeoutOrNull(DRAIN_TIMEOUT_MILLIS) { stdoutDeferred.await() }.orEmpty()
                    val stderr = withTimeoutOrNull(DRAIN_TIMEOUT_MILLIS) { stderrDeferred.await() }.orEmpty()
                    stdoutDeferred.cancel()
                    stderrDeferred.cancel()
                    RootCommandResult(
                        exitCode = TIMEOUT_EXIT_CODE,
                        stdout = stdout.trim(),
                        stderr = stderr.trim(),
                        timedOut = true,
                    )
                } else {
                    RootCommandResult(
                        exitCode = process.exitValue(),
                        stdout = stdoutDeferred.await().trim(),
                        stderr = stderrDeferred.await().trim(),
                        timedOut = false,
                    )
                }
            } catch (cancelled: CancellationException) {
                process.destroyForcibly()
                stdoutDeferred.cancel()
                stderrDeferred.cancel()
                throw cancelled
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                process.destroyForcibly()
                stdoutDeferred.cancel()
                stderrDeferred.cancel()
                RootCommandResult(
                    exitCode = INTERRUPTED_EXIT_CODE,
                    stdout = "",
                    stderr = interrupted.message.orEmpty(),
                )
            } finally {
                process.destroy()
            }
        }

    private fun writeScriptToStdin(
        process: Process,
        script: String,
    ) {
        // Ignore broken pipe if su exits immediately upon denying permission.
        try {
            process.outputStream.bufferedWriter().use { writer ->
                writer.write(script)
                if (!script.endsWith('\n')) {
                    writer.newLine()
                }
                writer.write("exit $?\n")
                writer.flush()
            }
        } catch (_: IOException) {
            // Broken pipe is expected when su terminates immediately.
        }
    }

    private companion object {
        const val SU_BINARY = "su"
        const val PROCESS_START_ERROR_CODE = -1
        const val TIMEOUT_EXIT_CODE = -2
        const val INTERRUPTED_EXIT_CODE = -3
        const val DRAIN_TIMEOUT_MILLIS = 1_000L
    }
}
