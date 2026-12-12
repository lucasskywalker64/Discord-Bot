# Verify ownership when releasing a guild

The guild can change hands during administrator review. When the bot is
present, the administrator can release the enrollment after a live ownership
check. When the bot is absent, the dashboard has already discarded the
requester's Discord tokens and cannot repeat that check on its own.

In that case the administrator approves the request conditionally. The same
requester must prove current ownership through fresh Discord authorization
before the installation releases the reviewed enrollment. This avoids keeping
user credentials or requiring a bot invitation solely for recovery.

Release clears the previous configuration. It gives the requester no account
access or automatic enrollment, even if they already manage another guild.
