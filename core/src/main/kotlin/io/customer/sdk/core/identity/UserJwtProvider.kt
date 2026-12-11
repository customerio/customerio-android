package io.customer.sdk.core.identity

/**
 * Fetches a fresh signed user JWT from your backend, so the SDK can replace a token before it
 * expires. The SDK calls it on a background thread, shortly before the token it holds for a user
 * expires and after Customer.io rejects that token as expired, and waits up to 10 seconds for it.
 */
fun interface UserJwtProvider {
    /**
     * Returns a new JWT for [userId], the user of the token being replaced, or null when your
     * backend can't sign one for them. Block until your backend answers. A token for another user
     * is ignored.
     */
    fun fetchUserJwt(userId: String): String?
}
