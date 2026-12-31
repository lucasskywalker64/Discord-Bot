# Account-scoped Twitch shoutouts with binding-fenced delivery

The **Auto-shoutout list** belongs to the **Dashboard account** and carries over
when its primary **Streamer link** is replaced. Discord guild owners and
administrators manage the list for an active enrollment whose account holder
still owns the guild. The public dashboard uses the same operations and requires
the authenticated account holder to be the current guild owner. Both entry
points require explicit confirmation to clear the list.

Twitch webhook subscriptions use an installation App Access Token. For
`channel.chat.message`, both condition IDs identify the linked streamer. The
streamer's grant supplies prior authorization with `user:read:chat` and
`user:bot`. Incoming raids use `channel.raid` scoped to the destination
streamer. The desired subscription for each `stream.online` and
`stream.offline` condition stays enabled while an active streamer link or a
followed-channel announcement needs it.

Send literal `!so <login>` through the selected chat account's existing Helix
User Access Token so third-party chat automation can see it. Twitch mirrors
these sends during Twitch Shared Chat, as with legacy IRC. An incoming mirrored
message from a collaborator's channel does not qualify as a trigger. The
administrator-provided chat account is a sender selection, independent of
Twitch Shared Chat.

PostgreSQL claims each login once per stream session and fences each pending
send to the streamer binding, stream and chat assignment. New sends expire after
two minutes. A shared-account pause cancels pending sends even if their enqueue
commits after the pause. An installation interruption requires a fresh stream
observation before delivery resumes, preserving claims when the same stream is
still live. Queue entries that have begun dispatch survive a restart as consumed
claims, so a lost provider response cannot cause another send. Rate limits and
definite transient failures can reschedule within the original expiry. Native
raid shoutouts use the streamer's own user grant, with two-minute broadcaster
and 60-minute target cooldowns. Raid entries expire after 15 minutes. Stream
offline and streamer teardown cancel obsolete raid work.

## Considered options

- IRC for chat intake would require a persistent connection for each reader.
  EventSub reuses the installation webhook and keeps reader authorization
  independent of the selected sender.
- App Access Token for outgoing chat could restrict delivery to the source during
  Twitch Shared Chat. It would require more authorization for private and
  administrator-provided chat identities. The maintainer chose to preserve the
  existing sender and Twitch's normal mirroring.
