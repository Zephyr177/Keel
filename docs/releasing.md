# Releasing Keel

[Release Keel](../.github/workflows/release.yml) runs when a new `v*` tag is
pushed. Manual runs always simulate. A tag push also simulates unless the
repository variable `KEEL_PUBLISH` is exactly `true`. The separate
[Cross-platform jars](../.github/workflows/bundles.yml) workflow remains
available for builds without publication. Normal CI builds and tests the
full Minecraft matrix on pushes to main and on pull requests.

## Choose the release scope

Commit [release.toml](../release.toml) alongside the changelog before tagging.
Use the exact version without the leading `v`, including any prerelease suffix.
For example, to ship only a new Minecraft version and a single older fix:

```toml
version = "0.1.0-alpha.2"
targets = ["26.4.1-*", "1.7.10-forge"]
```

| Selector | Included builds |
|---|---|
| `26.4.1` or `26.4.1-*` | Every available loader for that Minecraft version |
| `*-neoforge` | NeoForge for all supported Minecraft versions |
| `*-paper` | Paper/Folia plugin JARs for all supported Paper API targets |
| `1.21.1-fabric` | One exact Minecraft and loader pair |
| `all` | The full matrix, used alone |

Selectors form a union. Every selector must match at least one registered
target. A blank list or version mismatch stops the tag build. Unselected
targets keep their previous releases. The selected JARs share one Keel
version and each contains all 12 native platforms.

**Migration.** Move any existing `KEEL_TARGETS` selection into the file and
remove that Actions variable. A nonempty legacy variable stops tag runs
to prevent an unexpected full release.

## Review the recommendation

The CI summary shows likely affected targets for the PR or push. Release
runs compare HEAD with the nearest matching version tag reachable from
its first parent. Locally, use Python 3.11 or later from the repository root.

```sh
./gradlew --configure-on-demand :releaseTargets
python3 -B .github/release/scope.py --recommend
python3 -B .github/release/scope.py --recommend --base HEAD^
```

The comparison uses committed changes. Pass `--base <commit-or-tag>` when
a prior tag was a simulation or a partial release skipped relevant changes.
Review the suggested TOML against the changelog. Advice never changes
the build or publishes files.

- Version project files and edits confined to game rows in `Targets.kt`
  select their Minecraft targets. Platform changes follow Gradle's source
  sets and build scripts, including NeoForge releases using Forge sources.
- Chunk batch pacing follows the game's batch support. Shared runtime,
  shared build logic, unknown paths and missing history trigger a full
  review. Documentation and test-only changes usually suggest no release.
- The analysis cannot resolve every Stonecutter conditional or runtime
  dependency. Review any suggested targets outside the selected set.

## Preview without credentials

Use Python 3.11 or later. Run these commands from the repository root.

```sh
./gradlew --configure-on-demand :releaseTargets
python3 -B .github/release/release.py preview --tag v0.1.0-alpha.1
KEEL_TEST_TARGETS=build/release/targets.txt python3 -B -m unittest discover -s .github/release -v
```

The preview writes `build/release/plan.json` with file names, channels,
changelogs and per-platform metadata. The tests exercise uploads, conflicts
and recovery against in-memory services with synthetic file contents.
The target list comes from the Stonecutter projects registered by
[Targets.kt](../build-logic/src/main/kotlin/keel/Targets.kt).

To verify real [distribution JARs](native-bundles.md#building-the-native-libraries)
and construct the multipart bodies locally, use the matching tag and files.

```sh
python3 -B .github/release/release.py dry-run --tag v0.1.0-alpha.1 \
  --directory build/bundles --only 1.21.1-fabric,1.21.1-neoforge
```

Omit `--only` to use `release.toml` or pass `--only all` for the full matrix.
Quote wildcard selectors in the shell. A host-only JAR fails validation.
Neither command needs an actual Git tag, credentials or network access once
the target list and input files exist.

For a complete CI rehearsal, select **Actions → Release Keel → Run workflow**,
choose the branch, and enter the proposed tag. The optional comma-separated
targets override the file for that simulation. A standalone **Cross-platform
jars** run defaults to all targets and accepts the same selectors.

The workflow builds only selected Minecraft projects, runs shared tests,
tests packaged JNI on five runners, and saves the
`keel-bundles` and `keel-release-plan` Actions artifacts. It never creates
a GitHub release or sends files to either mod platform. The summary lists
selected and skipped targets. All publishing jobs use the exact
`targets.txt` stored with the JARs. Remote permission and catalog checks
run only on live tags.

Four runners test the finished JARs before uploading them: Linux and Windows
on x64 and ARM64. The macOS libraries are checked statically as Mach-O
binaries before packaging. Windows ARM64 uses Temurin 21 for the standalone
JNI probe. All other probes use JDK 25.
Each probe checks the JVM's platform before loading the native library.

## One-time setup

Create the two projects and grant the publishing accounts file upload rights.
In **Settings → Secrets and variables → Actions**, configure the following.

| Setting | Kind | Value |
|---|---|---|
| `MODRINTH_TOKEN` | Secret | [Personal token](https://modrinth.com/settings/pats) with user read, project and version read access, and version creation |
| `CURSEFORGE_TOKEN` | Secret | [CurseForge author upload token](https://authors.curseforge.com/), separate from a Core API key |
| `MODRINTH_PROJECT_ID` | Variable | Modrinth project ID, not the slug |
| `CURSEFORGE_PROJECT_ID` | Variable | Numeric CurseForge project ID |
| `KEEL_PUBLISH` | Variable | Enable last by setting to `true`. Remove it or set `false` to disable publication. |

GitHub supplies the workflow token. Only the GitHub release and CurseForge
receipt jobs request write access to repository contents. Restrict creation
of release tags to trusted maintainers and tag reviewed commits. Never put
tokens in the repository, tag, workflow inputs or release notes.

## Publish

Prepare a nonempty level-two heading in [CHANGELOG.md](../CHANGELOG.md).
The publisher looks for the exact version, then its base version, then
`## Unreleased`. For example, `## 0.1.0 — Unreleased` covers
`v0.1.0-alpha.1` through `v0.1.0`. Relative Markdown links resolve against
the tag. Missing notes or an unknown target stop the run.

| Tag example | Modrinth and CurseForge | GitHub |
|---|---|---|
| `v0.1.0-alpha.1` | alpha | prerelease |
| `v0.1.0-beta.2` | beta | prerelease |
| `v0.1.0-rc.1` | beta | prerelease |
| `v0.1.0` | release | release |

Push a new tag on the intended commit. The workflow passes its version to
Gradle as `-Pmod.version`, leaving `gradle.properties` unchanged.

```sh
git tag v0.1.0-alpha.1
git push origin v0.1.0-alpha.1
```

After builds and smoke tests pass, the workflow checks credentials, the tag
commit, selected archives and platform catalogs. It stages GitHub assets
in a draft and verifies their SHA-256 digests before publishing. Separate
jobs then send one file per Minecraft and loader pair to
[Modrinth](https://docs.modrinth.com/api/operations/createversion/) and
[CurseForge](https://support.curseforge.com/support/solutions/articles/9000197321-curseforge-upload-api).
Each upload includes both `Client` and `Server` on CurseForge and sets
`environment` to `client_or_server_prefers_both` on Modrinth. Either side
can use traffic monitoring alone. Keel transport optimizations require both.
Each job reports results and links in the Actions summary. A successful
upload can still require platform review.

## Recovery

Use **Re-run failed jobs** on the original run, or re-run the individual
platform job while the build artifact is retained. Keep the tag, project IDs
and target selection unchanged. A new build can produce different bytes.
The publisher refuses to replace existing files with different content.
It checks GitHub asset digests, Modrinth SHA-512 hashes and CurseForge file
receipts. Requests are paced, with backoff for rate limits and transient
read failures. The workflow stops at the first error in each platform job.

Keep the hidden `keel-release` JSON comment in the GitHub release body.
It records the commit, project IDs, file-set digest and CurseForge file IDs.
It contains no credentials. Avoid editing release notes during publication.

The CurseForge upload API does not list previous uploads. The job writes a
`pending` filename before each upload and replaces it with a receipt after
success. If the result is uncertain, inspect the project dashboard, including
files awaiting review. In the GitHub release editor, add the confirmed
filename and numeric file ID to `receipts` if accepted. If the upload
definitely failed, leave `receipts` unchanged. In either confirmed case
remove the `pending` property, preserve valid JSON and re-run just the
CurseForge job. If the result is still unknown, wait for confirmation.
