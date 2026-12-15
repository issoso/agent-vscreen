# ADR-011: Saved Queries, Private Queries and the 2.1.0 versionCode Plan

- **Status**: Accepted
- **Scope**: `cmd/ResultField.kt`, `cmd/FieldRead.kt`, `cmd/VScreenAsk.kt`, `api/PrivateQueries.kt`, `api/Mcp.kt`, `ui/TeachReview.kt`, `ui/FullscreenActivity.kt`, `ui/Overview.kt`, `host/Updates.kt`, `app/build.gradle.kts`

## Context
2.1.0 was tried in three unpublished alphas (versionCode 96–98): `ask --field` / `look --field`, routines saved as on-device queries, and a public MCP pairing limited to one numeric query. A review found reads that could match the wrong row, a waiting request nobody was told about, a grant without the usual strong confirmation, an 800 ms UI loop, a journal error that disabled the feature for good, new terms that did not match 2.0.x, and an update order in which the beta channel offered alphas.

## Decision
1. **Reads never guess.** A field needs one value, one row label and one page marker, read with OCR and compared with pixel-exact anchors; other apps and private inputs are masked. Missing, duplicate or changed matches stop with `NOT_FOUND`, `AMBIGUOUS` or `STALE_ELEMENT`. `look --field` and `ask --field` treat `null`, `false` and `""` as absent.
2. **Saved queries only run where the user is.** A query runs from its reviewed starting page on a background screen the user took over, never in the background or on a schedule, and the engine never navigates to the start by itself (`NOT_AT_START` does nothing; `PAGE_NOT_REACHED` stops at the step and allows a one-step repair). A changed signer allows delete only. Names are unique per app; at most 16 queries; each keeps its latest 8 revisions, dropping the oldest that is neither active nor the repair's parent. An unreadable store is set aside, not deleted.
3. **Private queries follow the existing request pattern.** A waiting request is listed in the home page's waiting group (`Needs` code 10) and posted as a notification; the user reviews it in the full-screen Saved queries › Private queries panel. Exposing a query is a `StrongConfirm` `LEVEL_UP` request (no hold) and is audited, as are revoke and share. The UI refreshes from the broker's revision flow and one timer to the nearest deadline, per #107, with no fixed-interval polling. Run lifetime is tied to the pairing, not to one access token. A broken journal is copied to `.broken` and replaced; only a failed copy disables the feature. Replies carry `ok` / `code` / `next` from `Codes.kt` (`UNAVAILABLE` → `ask_user`). The pairing option is hidden until a numeric query exists. One MCP server serves both ordinary and private pairings.
4. **versionCode plan.** 2.1.0 starts at **110**. 96–98 were used by local alpha builds and are never reused; 99–109 stay free for 2.0.x hotfixes, so a 2.0.5 can still ship below 2.1.0 and alpha installs can upgrade.
5. **Update order.** Within one version: alpha < beta < rc < stable. The beta channel offers only beta and rc; a stable install never sees prereleases.

## Consequences
- Older 2.0.x installs on the beta channel see 2.1.0-beta1 as newer; alpha testers upgrade in place.
- Field reads and query runs refuse more often than they guess; the refusal says which step and why, in the user's language.
- Private queries need the user on the phone for every run and every share, by design; there is no remote-only path.
