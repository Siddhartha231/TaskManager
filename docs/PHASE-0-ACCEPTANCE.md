# Phase 0 acceptance

The project owner accepted Phase 0 of the Daymark Scale-Up Plan ("Ship what exists") on
2026-12-02, after the closure audit recomputed the published release checksums.

## Release checksums

The v1.0.1 release (tag `v1.0.1`, commit `cc325752b120064c0c7899b5d39c0644f5319f8a`, built by
Actions run 46228001398, published 2026-11-29 05:13 UTC) was downloaded through the GitHub REST
API on 2026-12-02. Each archive was checked with `sha256sum -c` against its published
`.sha256` file, and GitHub's stored asset digest agreed. No asset was replaced after publication.

| Asset | Bytes | SHA-256 | Result |
| --- | ---: | --- | --- |
| `Daymark-v1.0.1-windows-x64.zip` | 78,302,144 | `a4f99239a58167d4d9e0df20645fa6d098956191bb4ec00b39ff3d6c1ea494a9` | OK |
| `Daymark-v1.0.1-macos-arm64.zip` | 74,806,546 | `a45c0f2af4f36884b2773dd0a558f553c818799dbfd6e2b223552e3f694212b6` | OK |
| `Daymark-v1.0.1-linux-x64.zip` | 79,660,281 | `1342179ddf9621f5c7ff80c3f4d8179654c94c0eed5cf3ce9b8103c091872502` | OK |

## Gates

| Plan step | Evidence |
| --- | --- |
| 2. Code on GitHub through pull requests | Pull requests #1 to #15, all merged except #10, the deliberate failing-CI demonstration |
| 3. CI on every push, required before merge | `ci.yml`; the **Protect main** ruleset requires the full Maven suite and the Windows MSI check |
| 4. Coverage and security checks | JaCoCo reports in CI (PR #11); CodeQL reviewed PR #13 |
| 5. Database in the per-user folder | `%LOCALAPPDATA%\Daymark` and platform equivalents; an older schema is refused, not migrated (approved change from the plan's copy-once step) |
| 6. Downloads for three systems | Windows, macOS and Linux archives with bundled Java 21; Linux smoke test without system Java in the release workflow |
| 7. v1.0 tag and README download link | v1.0.1 marked Latest; README links to it |

Recorded deviations: the database location and the no-migration rule replace the plan's
`%APPDATA%` copy-once step, and no manual first launch on a clean Windows or macOS machine
was recorded.
