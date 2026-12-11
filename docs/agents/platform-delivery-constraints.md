# Platform delivery constraints

Checked against official documentation on 2026-11-10. Research findings and proposed implications, not an accepted architecture decision. No credentials or production databases were read.

## Twitch EventSub

- Notifications are delivered at least once. A redelivery retains the same message ID, so consumers must deduplicate. Twitch also recommends checking message age and previously seen IDs against replay attacks. [EventSub overview](https://dev.twitch.tv/docs/eventsub/)
- EventSub does not promise strong delivery ordering. Twitch explicitly documents progress arriving before begin for Hype Trains. Do not infer a global or per-stream ordered log from arrival order. [Subscription types](https://dev.twitch.tv/docs/eventsub/eventsub-subscription-types/#channelhype_trainbegin)
- A webhook callback requires HTTPS on port 443. Verify HMAC-SHA256 over message ID, timestamp and the original request bytes using the subscription secret and a constant-time comparison. Return the verification challenge as the raw response body. Notifications require a prompt 2XX response; repeated failures can revoke the subscription as `notification_failures_exceeded`. Revocation also covers removed users and revoked authorization. The documented handler contract does not specify a retry count or a durable replay window. [Webhook handling](https://dev.twitch.tv/docs/eventsub/handling-webhook-events/)
- A lost WebSocket connection disables its subscriptions. Reconnect and recreate them; Twitch explicitly provides no replay for events missed during that gap. A server-requested reconnect using its reconnect URL is a separate, continuity-preserving flow. [WebSocket handling](https://dev.twitch.tv/docs/eventsub/handling-websocket-events/)
- `stream.online` and `stream.offline` need no broadcaster authorization grant. That does not remove transport authentication: webhook subscriptions use app access tokens; WebSocket subscriptions use user access tokens. [Stream subscriptions](https://dev.twitch.tv/docs/eventsub/eventsub-subscription-types/#streamonline), [transport authentication](https://dev.twitch.tv/docs/eventsub/handling-websocket-events/#authentication)
- Get Streams accepts app or user access tokens and filters by up to 100 user IDs, returning users currently broadcasting, their stream IDs and start times. This supports current-state reconciliation, not replay of every transition during an outage. [Get Streams](https://dev.twitch.tv/docs/api/reference/#get-streams)

Proposed implications: persist an authenticated notification and its deduplication key before acknowledging it. Monitor and reconcile subscription state. Recheck current stream state after delivery gaps and before delayed announcements. Define what happens when an entire broadcast was missed. EventSub can reduce polling; it cannot establish complete event history.

## Twitch chat credentials

Chat access has a different authorization boundary from public stream announcements. An installed chatbot can read or send as the streamer's own account using that user's token with `user:read:chat` and, for sending, `user:write:chat`. A cloud chatbot additionally needs the relevant chat account and channel grants. The chat account is an identity, not an app access token. Twitch's cloud-chat guide wording is imprecise about scopes on app tokens, so implement against the endpoint-specific requirements. [Chat authentication](https://dev.twitch.tv/docs/chat/authenticating/)

For `channel.chat.message`, the chatting user grants `user:read:chat`; app-token use additionally requires that user's `user:bot` grant and either the streamer's `channel:bot` grant or moderator status. Notification sources therefore need not become connected streamers or provide chat credentials. [Chat subscription authorization](https://dev.twitch.tv/docs/eventsub/eventsub-subscription-types/#channelchatmessage)

## Discord sends and transcript links

Create Message supports a nonce of up to 25 characters. With `enforce_nonce=true`, Discord returns the existing same-author message for a reused nonce within the past few minutes. This is a limited deduplication window, not permanent idempotency. Fetching a saved guild message requires `VIEW_CHANNEL` and `READ_MESSAGE_HISTORY`; message content and attachments can also depend on the privileged message-content intent. [Message resource](https://docs.discord.com/developers/resources/message#create-message)

Inference: a timeout or crash after Discord accepted a message but before the bot saved its ID leaves an uncertain outcome. A database transaction or outbox cannot atomically commit with Discord. Retry with the same enforced nonce promptly; define a reconciliation or administrator policy for uncertainty beyond its window. Do not claim indefinite exactly-once announcements.

Attachment CDN URLs expire. Discord refreshes them in the client and on newly fetched message payloads. A saved raw attachment URL is therefore unsuitable as a permanent transcript link. [Signed attachment URLs](https://docs.discord.com/developers/reference#signed-attachment-cdn-urls)

Inference: keep message/channel identifiers when using Discord as the transcript store, and account for the reader's channel access and deletion. Independently hosted transcripts need their own retention and access policy; Discord permissions do not automatically protect a separate host.

## Limit of persistent timers

Persistence recovers scheduled intent, including obsolete intent. Proposed acceptance wording: before claiming or retrying a task, check its current configuration revision, cancellation state and any expiry; obsolete work must not start. If an external request is already in flight, a later disconnect or configuration change cannot retroactively cancel it. Even a fresh Twitch lookup can become outdated before Discord accepts a send. Define this race explicitly instead of promising that no stale external action can ever occur.
