# Triage labels

Map skill roles to these repository labels. Preserve existing type, priority
and progress labels; they describe different parts of an issue's state.

| Role in mattpocock/skills | Label in this repository | Meaning |
| --- | --- | --- |
| `needs-triage` | `status: needs triage` | Needs maintainer evaluation. |
| `needs-info` | `status: needs info` | Waiting for missing information. |
| `ready-for-agent` | `status: ready for agent` | Specified and ready for agent implementation. |
| `ready-for-human` | `status: ready for human` | Requires human implementation. |
| `wontfix` | `status: won't fix` | Will not be implemented. |

An agent-ready issue has bounded scope, resolved implementation decisions,
observable acceptance criteria and a verification approach. Record blocking
dependencies separately and apply the [tracker's prerequisite rule](issue-tracker.md#operations)
before starting work.

Use one triage role at a time and remove an obsolete role when changing it.
Readiness is not a substitute for the existing progress labels such as
`status: in progress`, `status: review needed` and `status: complete`.

`status: fixed-in-dev` means the implementation is verified and integrated on
develop, while the issue stays open until its closing reference reaches main.
