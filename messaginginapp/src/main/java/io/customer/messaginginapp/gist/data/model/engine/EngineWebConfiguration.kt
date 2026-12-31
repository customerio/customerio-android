package io.customer.messaginginapp.gist.data.model.engine

internal data class EngineWebConfiguration(
    // Empty when no site ID is configured, which is fine when a public key is set
    val siteId: String,
    val dataCenter: String,
    val messageId: String,
    val instanceId: String,
    val endpoint: String,
    val livePreview: Boolean = false,
    val properties: Map<String, Any?>? = null,
    val customAttributes: Map<String, Any>? = null,
    val colorScheme: String? = null,
    // Public (pk_) API key, the renderer sends it as `?key=` alongside siteId when set
    val key: String? = null,
    // Sent to the renderer next to the options, not inside them, so it is kept out of the options JSON
    @Transient val capabilities: List<String> = emptyList()
)

/**
 * How far the system bars, display cutout and keyboard reach into the message view from each edge, in
 * CSS px (dp). The renderer uses them in place of `env(safe-area-inset-*)`, which older WebViews
 * report as 0.
 */
internal data class RendererSafeAreaInsets(
    val top: Int,
    val right: Int,
    val bottom: Int,
    val left: Int
)

/** Features the SDK tells the renderer it supports. Each name must match the renderer's. */
internal object RendererCapability {
    /** The SDK sizes a full-screen modal itself, so the renderer can stretch the message to fill it. */
    const val FULL_SCREEN = "FullScreen"
}
