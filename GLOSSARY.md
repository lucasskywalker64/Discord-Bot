# Discord-Bot

Terms for the bot's Discord, Twitch, and YouTube integrations.

## Language

**Bot installation**:
A deployment of the bot serving its own guilds and holding its own administrator-controlled credentials.

**Administrator**:
The person responsible for running a bot installation and managing its installation-wide settings and shared credentials.
_Avoid_: Operator.

**Dashboard user**:
A person identified by the Discord identity currently linked to their dashboard account.
_Avoid_: Streamer, before a Twitch account has been connected.

**Dashboard account**:
A persistent account with one current Discord identity, at most one connected streamer identity and at most one managed guild. Its connected identities can be replaced while retaining the account.

**Guild**:
A Discord server served by the bot.
_Avoid_: Server, when it could mean the machine hosting the bot.

**Guild enrollment**:
The association between a **Dashboard account** and its managed **Guild**. Transferring ownership on Discord leaves this association in place.

**Bot presence**:
Whether the bot is installed in a **Guild**. Removing the bot pauses service and preserves its **Guild enrollment** and settings. Reinviting the bot resumes service automatically.

**Guild detachment**:
The **Dashboard user**'s decision to end their account's **Guild enrollment** and clear its operational settings.

**Guild release request**:
A current Discord owner's request for an **Administrator** to end a **Guild enrollment** held by another **Dashboard account**.

**Conditional release approval**:
An **Administrator**'s approval of a **Guild release request** that still requires the requester to prove current ownership. The **Guild enrollment** remains in place until that proof succeeds.

**Guild release**:
The end of a **Guild enrollment** and removal of its operational settings following an **Administrator**'s review and verification of current ownership. The owner can then enroll the **Guild** independently.

**Guild replacement**:
A switch from one managed **Guild** to another on the same **Dashboard account**. Confirming the switch commits the account to leaving the old guild even if enrollment of the new guild fails.

**Destination reservation**:
An exclusive claim on a **Guild** for a confirmed **Guild replacement**. It holds the guild for the **Dashboard account** until activation, abandonment, loss of ownership or expiry.

**Core guild settings**:
Guild-scoped bot configuration requiring both current Discord guild ownership and the matching enrolled **Dashboard account** to read or change. Distinct from feature-specific Discord commands that operate under their own Discord permissions without a **Dashboard account**.

**Reaction-role mapping**:
A **Guild**-scoped association between one Discord message reaction (channel, message, and Unicode or guild-owned custom emoji) and one assignable guild role, unique per role and per message-emoji pair within the **Guild**.

**Support ticket**:
A **Guild**-scoped private Discord support channel numbered sequentially within its **Guild** and owned by its opener's raw Discord identity without requiring a **Dashboard account**.
_Avoid_: Dashboard ticket, account ticket.

**Ticket panel**:
A Discord message posted in a **Guild** text channel whose button lets members open a **Support ticket**.

**Ticket reservation**:
A persisted, leased creation claim for a **Support ticket** that counts toward the opener's active ticket limit and correlates the Discord channel for recovery if the create response is lost.

**First-reply deadline**:
The cutoff time by which a **Support ticket**'s opener must send their first message before the ticket becomes eligible for automatic closure; cleared once the opener replies.
_Avoid_: Inactivity timeout, when that would imply staff replies reset it.

**Ticket staff**:
A **Guild** administrator (including the **Guild** owner) or a member holding the **Guild**'s configured support role, authorized to claim a **Support ticket** and manage its **Ticket participant**s in Discord without a **Dashboard account**.
_Avoid_: Administrator, ticket moderator.

**Ticket participant**:
A raw Discord user identity explicitly added to a **Support ticket** for direct channel access, distinct from the ticket's opener and from inherited role access, retained independently of **Guild** membership or **Dashboard account** state.
_Avoid_: Ticket member.

**Transcript reader**:
A person authorized to view a retained **Transcript snapshot** and its archived attachments, independently of having a **Dashboard account** or current **Guild** membership.

**Transcript snapshot**:
A versioned, close-time capture of a **Support ticket**'s message history and metadata, retained independently of the Discord channel and rendered on demand with the deployed template.
_Avoid_: Rendered transcript, cached HTML.

**Transcript access snapshot**:
The immutable close-time set of raw Discord user identities authorized as **Transcript reader**s for a **Support ticket**, unaffected by later role, membership, ownership, or **Dashboard account** identity changes.
_Avoid_: Ticket ACL, reader list.

**Ticket attachment**:
A close-time archival record for a Discord message file belonging to one retained **Support ticket**, capturing its archival outcome, original filename, and at most one authoritative object reference.
_Avoid_: S3 key, transcript file.

**Twitch account**:
A Twitch identity that can fill the streamer role, the chat role, or both.

**Streamer**:
The Twitch account whose broadcasts and channel features a guild's integration
serves.
_Avoid_: Broadcaster as a separate domain concept; Twitch APIs use that name
for the streamer.

**Twitch notification source**:
A Twitch channel a **Guild** follows for live and offline announcements. A **Guild** can follow multiple sources independently of its connected **Streamer**.

**Tracked reward**:
A **Streamer**-scoped Twitch Channel Points custom reward with one tracking mode and cumulative per-user redemption totals. Switching modes or removing the configuration retains totals under the original streamer identity.

**FIRST tracking**:
A **Tracked reward** mode that counts every redemption, retains totals in descending order, and sends the ordinary count reply in Twitch chat.

**Check-in reward**:
A **Tracked reward** in check-in mode with VIP enablement, a positive redemption threshold, and a VIP duration in days.

**Managed VIP**:
A temporary Twitch channel VIP grant issued and tracked by the bot for one viewer under a specific **Streamer**'s identity with a persisted expiration time. Distinct from an unmanaged VIP granted outside the bot, which the bot never adopts or removes.

**Auto-shoutout list**:
A **Dashboard account**'s list of Twitch logins eligible for one chat-triggered
`!so` per stream session through its configured **Chat account**. The list
carries over when the account replaces its **Streamer link**.

**Chat account**:
The Twitch account used to send chat messages for a streamer's integration.
It may be the streamer's own account or a separate account.
One chat account may serve multiple streamer integrations.
_Avoid_: Bot account, when that would imply it must differ from the streamer.

**Administrator-provided chat account**:
A chat account supplied and controlled by the bot administrator that multiple
streamer integrations may use. Streamers control their choice to use it,
not the account itself or its use by other integrations.

**Streamer link**:
The exclusive association between a **Dashboard account** and its single **Streamer**.
_Avoid_: Primary Twitch pairing, streamer binding.

**Chat assignment**:
The non-exclusive binding of a **Chat account** to a **Dashboard account**'s active **Streamer link** in a chosen mode (streamer, private, or administrator-provided). Detaching or replacing the **Streamer link** clears it.
_Avoid_: Chat link, chat pairing.

**Twitch grant**:
A **Bot installation**'s retained provider authorization for a **Twitch account**, held by a **Dashboard account** or **Administrator**, carrying verified capabilities that can be shared across roles without duplicating credentials.
_Avoid_: Twitch token, OAuth session.

**Local detachment**:
Removing a **Streamer link**, **Chat assignment**, or **Administrator-provided chat account** in the **Bot installation** without revoking the underlying authorization at Twitch.
_Avoid_: Provider revocation.

**YouTube notification source**:
A YouTube channel a **Guild** follows for upload and live stream announcements. A **Guild** can follow multiple sources with independent announcement settings.

**Initial upload cutoff**:
The timestamp recorded when a **YouTube notification source** is first verified. Ordinary uploads published earlier are ignored, and later renewals or public-URL changes do not move it.
