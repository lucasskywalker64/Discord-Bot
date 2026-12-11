# Domain documentation

The [rewrite spec](https://github.com/lucasskywalker64/Discord-Bot/issues/36)
owns shared rewrite decisions. Read it and the affected issue before changing
architecture or writing an implementation spec. Record proposed changes to
accepted decisions explicitly on GitHub.

Use a single-context documentation layout. When present, read root
`GLOSSARY.md` for domain terms and relevant `docs/adr/` records for decisions.
Use their vocabulary in specs, tickets, interfaces and tests.

Create glossary entries through `domain-modeling` when terms are resolved and
ADRs when a consequential trade-off needs its own rationale. Missing glossary
or ADR files are not a setup error. Create them when there is content to record,
and link to existing decisions rather than duplicating them.
