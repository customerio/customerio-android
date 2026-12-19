package io.customer.datapipelines.testutils.utils

import io.customer.datapipelines.handoff.DataPipelinesDiagnostics
import io.customer.datapipelines.handoff.DataPipelinesLogTail
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.core.util.CioLogLevel
import io.customer.sdk.core.util.Logger

/**
 * Runs [block] with the hand-off log on ([logTailOn]) or off, and returns the decision lines
 * (`io=decision`) the SDK logged meanwhile, plus "flush" wherever [onFlush] was called, so a test can
 * check a line came before the flush it describes.
 */
internal fun decisionLines(logTailOn: Boolean, block: (onFlush: () -> Unit) -> Unit): List<String> {
    val lines = mutableListOf<String>()
    SDKComponent.overrideDependency<Logger>(object : Logger {
        override var logLevel: CioLogLevel = CioLogLevel.DEBUG
        override fun setLogDispatcher(dispatcher: ((CioLogLevel, String) -> Unit)?) = Unit
        override fun info(message: String, tag: String?) = Unit
        override fun error(message: String, tag: String?, throwable: Throwable?) = Unit
        override fun debug(message: String, tag: String?) {
            if (message.contains(" io=decision")) lines += message
        }
    })
    // An SDK the test set up may have fixed the log's answer already
    DataPipelinesLogTail.unresolve()
    DataPipelinesDiagnostics.setEnabledForTesting(logTailOn)
    try {
        block { lines += "flush" }
    } finally {
        DataPipelinesDiagnostics.setEnabledForTesting(null)
        DataPipelinesLogTail.unresolve()
    }
    return lines
}
