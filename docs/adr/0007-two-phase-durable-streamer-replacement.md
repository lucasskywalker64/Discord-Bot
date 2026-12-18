# Use two-phase durable teardown before activating a replacement streamer

Primary **Streamer** replacement commits the **Dashboard account** to leaving
its current **Streamer link** (`DEACTIVATING`), reserves the verified target
Twitch ID in PostgreSQL (`PENDING_ACTIVATION`) with its confirmed **Twitch
grant**, stops obsolete streamer-specific work and subscriptions through a
pluggable lifecycle port with scheduled retries, and activates the new link
(`ACTIVATING` -> `ACTIVE`) only after teardown completes. Each link carries an
immutable `binding_id` so stale callbacks and tasks from a prior binding are
ignored.

**Local detachment** routes through the same `DEACTIVATING` teardown path before
removing the link and any unreferenced local grant. Confirmed replacements
support explicit abandonment and expire after 24 hours without progress,
releasing the reservation while teardown finishes. Before activation, the
installation rechecks live guild ownership if an active enrolled guild exists,
canceling activation if ownership was lost mid-switch.

## Considered Options

- **Immediate atomic swap with async teardown**: simpler to implement, but
  allows the replacement streamer to become active before obsolete provider
  subscriptions and scheduled work for the previous streamer have been stopped.
- **Synchronous teardown inside the HTTP request without persistence**: fails
  under transient provider outages or restarts, leaving the user without a
  recoverable transition state or target uniqueness claim.
