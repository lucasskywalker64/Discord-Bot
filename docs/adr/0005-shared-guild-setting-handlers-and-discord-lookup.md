# Share guild-setting handlers with adapter-specific Discord lookup

Discord slash commands and public dashboard HTTP endpoints invoke the same
transport-independent application commands, queries and handlers for guild
settings. The shared handlers own current-ownership authorization, validation,
bounded PostgreSQL transactions and typed outcomes; the Discord and HTTP
adapters own only transport parsing, interaction acknowledgment and response
formatting.

To verify live Discord ownership, bot presence and target channels without
coupling handlers to either transport, handlers query a single Discord lookup
port backed differently per adapter. Discord interactions pass a view of the
live JDA gateway guild from the event, avoiding extra REST round-trips and
rate-limit exposure on slash commands. HTTP requests call Discord REST directly
and verify the serving application ID against the enrollment claim, keeping the
browser independent of gateway reconnection or cache staleness.

## Considered Options

- **Discord REST for both adapters**: would add multiple outbound HTTP calls to
  every slash command even though the gateway event already carries the live
  guild and channel state.
- **JDA gateway cache for HTTP requests**: would couple browser settings to
  gateway connectivity and skip live application-ID verification when tokens or
  sessions change.
