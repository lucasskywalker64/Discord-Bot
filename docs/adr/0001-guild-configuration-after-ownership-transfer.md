# Require ownership and enrollment for core guild settings

Only the current Discord owner whose identity matches the enrolled dashboard
account may read or change core guild settings through Discord or the dashboard.
Allowing ownership alone would let a new owner use Discord commands to change
an integration still linked to someone else's account.

After an ownership transfer, existing integrations continue running while
neither party can manage core settings. The account holder can detach the
guild, or the administrator can release it after review, so the new owner can
enroll it. Ticket staff and member commands keep their own permission rules.
