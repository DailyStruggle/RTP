# leafrtp-ADR-087 - Release Cadence: Contractual Pro Patches, Discretionary Lite Releases, One Version Line

**Status:** Accepted
**Formerly:** ADR-117
**Date:** 2026-10-18
**Amends:** [leafrtp-ADR-078](leafrtp-ADR-078-superseding-adr-024-sla-and-support-tier.md) section 2.3 ("Release Staging"), [ADR-108](../../../../docs/adr/ADR-108-all-mit-licensing-pro-as-support.md) decision 2 ("Pro sells service, not code")

## Context

ADR-100 section 2.3 staged releases by edition: Pro marketplaces get "continuous production and early-access builds", and the free channels (Modrinth, Hangar, GitHub Releases) get "stable milestone builds ... 1-2 weeks post-commercial release". ADR-108 decision 2 kept "early-access release staging" in the list of things Pro buys. Both were carried over from the open-core split (ADR-024, ADR-061) and were not re-checked when ADR-108 made Pro a service, not code.

The staging contradicts that model:

1. **It sells code by time.** A holding period makes the newest code Pro-only for that period, which ADR-108 decision 4 forbids for features ("no feature shall be made Pro-exclusive").
2. **It withholds nothing.** The source is public on `V3` under MIT; anyone can build either jar. A delay only keeps known-bad builds on the official free channels (e.g. the 3.3.0 cooldown and portal fixes would have waited a week on Modrinth).
3. **It costs maintenance.** A separate `liteVersion` property, version-scheme workarounds (four-part or two-part Lite numbers), roll-up release notes and tag collisions all exist only to keep the editions apart.

The actual difference between the editions is obligation, as with Red Hat Enterprise Linux and Fedora: a paying Pro customer with a real problem is owed a fix under the support terms; a Lite user is not owed anything, and Lite releases happen because the maintainer wants to publish them.

## Decision

1. **One version line.** Both jars are built from the same commit with the same `version` (`gradle.properties`); `liteVersion` is removed. Every version number names exactly one commit.
2. **Pro releases are contractual.** Pro (`release-bbb.yml`, BuiltByBit) receives every release, including patch releases cut to resolve a paying customer's reported problem. Shipping such a patch is part of the support obligation (ADR-100 section 2).
3. **Parallel automated release on SemVer PR merge (amended 2026-12-17).** Both `release-bbb.yml` (BuiltByBit Pro) and `release.yml` (GitHub Releases, Modrinth, Hangar) trigger automatically in parallel when a strict SemVer release PR (`X.Y.Z`, `vX.Y.Z`, or `VX.Y.Z`, with optional `-alpha`/`-beta`/`-rc` suffix) is merged into `V3`/`V2`/`V1`, and both retain manual `workflow_dispatch` for re-runs or ad-hoc releases. Each workflow checks its target channel(s) and Git tag in `gate` before building and skips build and publish jobs for already-published versions/channels (keeping `v<version>` tag creation idempotent and race-safe, and skipping redundant storefront description PATCHes when unchanged). Each distribution channel remains owned by exactly one workflow, and there shall be no holding period.
4. **No early access as a product.** Purchasing Pro buys priority/SLA support (including patches owed under it) and sponsorship, not earlier access to code. Pre-releases (beta / RC), if published, are offered on the same terms to both editions.

## Alternatives Considered

| Alternative | Why Rejected |
|-------------|--------------|
| Keep ADR-100 section 2.3 (Lite 1-2 weeks behind) | Time-limited paywall on public MIT code; leaves known bugs on the free channels; contradicts ADR-108. |
| Four-part Pro sub-patches (`3.3.0.1`) rolled up into Lite | Works with the tooling, but needs a second version line, roll-up release notes and tag handling to model a delay this ADR removes. |
| Lite on minor lines only (`3.3` when Pro moves to `3.4.0`) | Same cost as above; Lite users wait for a whole minor line for fixes. |
| Opt-in early-access pre-releases for Pro only | Still sells code by time; pre-releases are open to both editions instead. |

## Consequences

- **Positive:**
  - The free listings never wait on a fixed timer for fixes that are already public on `V3`.
  - One version, one tag, one changelog section per release; `release.yml` and `release-bbb.yml` read the same `version`.
  - Pro's value is stated as what is actually guaranteed: response and fixes for the buyer's problem.
- **Negative / Trade-offs:**
  - Lite can lag Pro when the maintainer does not publish a patch to the free channels; that lag is a choice, not a policy, and the code is public either way.
  - Both workflows still publish under `v<version>`; `release.yml` titles the shared GitHub Release `"LeafRTP <version>"` when the free default release ships that version.

## References

- `.github/workflows/release.yml`, `.github/workflows/release-bbb.yml`, `gradle.properties`.
- [`docs/dev/PUBLISHING.md`](../../../../docs/dev/PUBLISHING.md) - release procedure.
- [`docs/dev/LICENSING.md`](../../../../docs/dev/LICENSING.md) - edition comparison.
- [leafrtp-ADR-078](leafrtp-ADR-078-superseding-adr-024-sla-and-support-tier.md), [ADR-108](../../../../docs/adr/ADR-108-all-mit-licensing-pro-as-support.md).
