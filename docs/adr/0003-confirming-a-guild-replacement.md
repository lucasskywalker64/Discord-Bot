# Reserve the destination only when the user confirms a guild replacement

Selecting a destination starts one resumable enrollment or replacement per
account. Preparation can wait indefinitely because it leaves the current guild
running and gives the account no claim on the destination. Saving the selection
does not extend the lifetime of a Discord authorization.

Confirmation secures the destination and commits the account to leaving the
old guild. Discord calls can fail after taking effect, so the bot records
progress and verifies departure before activating the destination. Restoring
the old integration could require a new invitation and the owner's consent.

The account holder can abandon the destination immediately. Abandonment, loss
of ownership or 24 hours without progress releases the reservation while
departure from the old guild continues. Changing the Discord login during a
confirmed switch requires the new identity to prove ownership and confirm the
destination again within the existing deadline. Once a reservation ends without
activation, the account holder may prepare another destination but must wait
for verified departure before confirming it.
