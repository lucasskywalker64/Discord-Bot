# Keep guild enrollment separate from stored settings

The [legacy import](https://github.com/lucasskywalker64/Discord-Bot/issues/75)
can restore guild settings before anyone proves ownership. Ordinary enrollment
reuses those settings after verification, so imported guilds need no separate
claim flow. Neither stored settings nor bot membership alone enables service.

Removing the bot pauses service and preserves enrollment and settings.
When the bot rejoins, service resumes automatically without another sign-in
or dashboard confirmation. This also applies if removal and reinvitation
both happened while the installation was offline. The gateway must confirm
membership before the bot can work. A temporary outage does not establish
that the bot was removed.

An invitation grants no dashboard access or permission to change settings.
The enrolled account and current Discord owner must still match for those
changes. The dashboard offers a targeted invitation when the bot is absent.

Explicit detachment and administrator release both clear operational settings
even if the same account later enrolls the same guild. This prevents a future
enrollment from silently resuming old work. Ticket history, transcripts, audit
records and historical access remain intact.
