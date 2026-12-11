# Discord-Bot

Terms for the bot's Discord and Twitch integrations.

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

**Transcript reader**:
A person authorized to view a retained ticket transcript, independently of having a dashboard account.

**Twitch account**:
A Twitch identity that can fill the streamer role, the chat role, or both.

**Streamer**:
The Twitch account whose broadcasts and channel features a guild's integration
serves.
_Avoid_: Broadcaster as a separate domain concept; Twitch APIs use that name
for the streamer.

**Twitch notification source**

A Twitch channel a guild follows for announcements. A guild can follow multiple
sources independently of its connected streamer.

**Chat account**:
The Twitch account used to send chat messages for a streamer's integration.
It may be the streamer's own account or a separate account.
One chat account may serve multiple streamer integrations.
_Avoid_: Bot account, when that would imply it must differ from the streamer.

**Administrator-provided chat account**:
A chat account supplied and controlled by the bot administrator that multiple
streamer integrations may use. Streamers control their choice to use it,
not the account itself or its use by other integrations.
