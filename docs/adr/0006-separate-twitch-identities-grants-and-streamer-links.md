# Separate Twitch identities, grants, and streamer links

Store canonical Twitch identities, per-owner **Twitch grants**, and exclusive
**Streamer links** as separate records rather than attaching OAuth tokens
directly to a **Dashboard account** or a role assignment. Primary 1:1
uniqueness applies only to the **Streamer link**, while a single **Twitch
grant** is unique per `(owner, twitch_user_id)` so one **Twitch account** can
fill both streamer and chat roles for the same account without duplicating
refresh credentials or risking refresh-token races.

**Local detachment** removes the **Streamer link** and deletes the local
**Twitch grant** only when no other role still references it, without calling
Twitch's provider revocation endpoint. Keeping the canonical Twitch identity
row intact preserves historical audit, reward, event, and VIP attribution under
the original streamer ID, and avoids breaking unrelated roles or external
sessions on local disconnect.

## Considered Options

- **Store tokens directly on `dashboard_account` or per role**: duplicates
  refresh tokens when the same Twitch identity fills both streamer and chat
  roles, causing concurrent refresh rotations to invalidate each other.
- **Call Twitch `/oauth2/revoke` on local detach**: would revoke tokens still
  needed by other roles or user sessions and conflate local unlinking with
  provider-side revocation.
