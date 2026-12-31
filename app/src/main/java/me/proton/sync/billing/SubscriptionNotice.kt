package me.proton.sync.billing

/** Who is told, on the sign-in screen and in the setup guide, that the app requires a subscription (B-149). */
object SubscriptionNotice {

    /**
     * Whether [state] is somebody without a subscription. One that ended, is paused, on hold or not paid for has its own
     * words on the subscription card, and no free days to look forward to.
     */
    fun isFor(state: SubscriptionState): Boolean = state is SubscriptionState.Unknown || state is SubscriptionState.NoSubscription
}
