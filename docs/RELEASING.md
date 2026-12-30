# Releasing the Kotlin SDK

A **maintainer** of this repository can cut a complete release: the gates, Maven Central, the tag
and the GitHub release all come out of one workflow dispatch. Nothing in the procedure needs the
repository owner or a Sonatype login.

Maintainer means `admin` or `maintain` — see [Who can release](#who-can-release).

The repository secrets have to be set up once, and that is not done yet. Read
[Before the first run](#before-the-first-run) before you try.

## Cut a release

1. **Move the entries out of `## [Unreleased]`** in `CHANGELOG.md` into a `## [0.5.0] — 2027-01-15`
   section, bump `tracive.version` in `gradle.properties` to match, and merge that to `main`. The
   changelog section becomes the GitHub release body, so this is where the notes are written.
2. **Actions → Release → Run workflow** on `main` (only a dry run may use another branch), with `version` = `0.5.0` (no `v` prefix).
3. Wait. Most of it is the macOS gates.

| Stage | What it does |
| --- | --- |
| `preflight` | Version format, `gradle.properties` agreement, changelog section, not already released, secrets present |
| `verify` | The full `ci.yml` gate set — ktfmt, `apiCheck`, common tests on JVM and on the iOS simulator, `build` |
| `publish` | Builds `TraciveReportCore.xcframework.zip`, then publishes `com.pleistocent:tracive-sdk`, `com.pleistocent:tracive-sdk-extended` and `com.pleistocent:tracive-sdk-extended-ui` to Maven Central as one deployment |
| `github-release` | Waits up to an hour until Maven Central serves all three, then pushes the tag `v0.5.0` and creates the GitHub release with the zip |

**Kotlin goes first.** The Swift, Flutter and React Native SDKs of the same version need the zip on
this release and its SHA-256, which the run summary prints.

**Rehearse it with `dry_run`.** Same checks, same builds, but it publishes nothing and tags nothing.
It signs with a throwaway key, so it works before the secrets exist. The zip is attached to the run;
its checksum is not the one of the real release, which builds its own.

## What the workflow will refuse to do

- **Release a version that is not `x.y.z`**, or one where `gradle.properties` disagrees with the
  version you typed. The coordinates come from `gradle.properties`; a mismatch would publish one
  version under another's tag, permanently.
- **Release a version with no changelog section.** This is the check that catches the commonest
  mistake here — publishing with the notes still under `## [Unreleased]`.
- **Release a version that already has a tag, or is already on Maven Central.** Central is
  immutable: a bad artifact can be superseded, never replaced or deleted.
- **Run without the four publishing secrets.** Checked in the first minute rather than inside
  Gradle an hour later.

## Before the first run

Add four repository secrets: Settings → Secrets and variables → Actions. This needs repository
**admin** rights, and is the only part of releasing that does.

| Secret | What it is | Where it comes from |
| --- | --- | --- |
| `MAVEN_CENTRAL_USERNAME` | Central Portal user token, username half | [central.sonatype.com/usertoken](https://central.sonatype.com/usertoken), signed in as described below |
| `MAVEN_CENTRAL_PASSWORD` | Central Portal user token, password half | the same token |
| `SIGNING_IN_MEMORY_KEY` | The GPG secret key that signs the artifacts, **ASCII-armored** | `gpg --export-secret-keys --armor <KEY_ID>`, for the key that signed the earlier releases — paste the whole block, `-----BEGIN PGP PRIVATE KEY BLOCK-----` line included |
| `SIGNING_IN_MEMORY_KEY_PASSWORD` | Passphrase for that key | — |

**Generate the token in the Central account that owns the namespace.** Its account menu shows the
company as the organisation. Central treats each sign-in method as a separate account, and a token
from any other one logs in without an error. The release then fails an hour later, at Central's
validation, with `Namespace … is not allowed`. The preflight cannot tell the two apart.

The token is not the Sonatype account password. The GPG **public** key has to be on a public
keyserver, or Central rejects the deployment with a signature error that says nothing about
keyservers.

## Why the deployment publishes itself

The publish step runs `publishAndReleaseToMavenCentral`. The plain `publishToMavenCentral` uploads
the deployment as `USER_MANAGED`, where it waits in
[the Central Portal](https://central.sonatype.com/publishing/deployments) until whoever owns the
Sonatype account presses **Publish** — the one step in the pipeline a maintainer has no way to
perform, and the reason a release could previously be started but not finished. Central's
validation still runs either way, so a deployment Central rejects fails the job rather than
shipping.

All modules go out in one deployment, so either every one of them is released or none is.

That removes the second pair of eyes, and the only thing standing in for it is who is allowed to
start the run — see below.

## Who can release

The `authorize` job runs first and fails the workflow unless the person who dispatched it is
`admin` or `maintain` on this repository. `workflow_dispatch` already requires write access, so
what this adds is the gap between "anyone who can push" and "someone who owns this package".

A re-run of failed jobs does not repeat this check: it can only finish what a maintainer started.

A GitHub
[environment](https://docs.github.com/en/actions/reference/workflows-and-actions/deployments-and-environments)
with required reviewers on the `publish` job would add an approve button, and GitHub would enforce
it rather than a step. This repository is public, so it is available; it is not set up.

Granting a collaborator `maintain` rather than `write` is what makes them a releaser.

## When something goes half-wrong

Look at which job is red. Once Central has the version, a new run cannot finish it: `preflight`
refuses a version that is already released.

**`preflight` or `verify`.** Nothing was published and nothing was tagged. Fix it and dispatch again
with the same version.

**`github-release`, for example because Central was slow.** The version is on Central for good, and
only the tag and the GitHub release are missing. Once this answers 200, open the run and choose
**Re-run failed jobs**, not "Re-run all jobs":

```bash
curl -sI https://repo1.maven.org/maven2/com/pleistocent/tracive-sdk-extended-ui/0.5.0/tracive-sdk-extended-ui-0.5.0.pom | head -1
```

It repeats that job alone, on the same commit and with the same zip. GitHub allows it for 30 days.

**`publish`.** Read the log before doing anything.

- It has no `Uploaded bundle to Central Portal` line, or Central answered `FAILED`: nothing was
  released. Fix the secret and use **Re-run failed jobs**, or fix the code and dispatch again.
- It uploaded and then lost contact with Central: the version may still come out. Give the `curl`
  above an hour. If it answers 200, finish by hand as below. If it stays 404, whoever owns the
  Central account has to look at the deployment in the portal first.

**Finishing by hand,** when a re-run is not possible:

```bash
gh run view <RUN_ID> --json headSha --jq .headSha      # the commit to tag
gh run download <RUN_ID> -n release-notes
gh run download <RUN_ID> -n xcframework
shasum -a 256 TraciveReportCore.xcframework.zip        # the one in the run summary
git fetch origin && git tag -a v0.5.0 -m "tracive-sdk 0.5.0" <SHA> && git push origin v0.5.0
gh release create v0.5.0 TraciveReportCore.xcframework.zip --title 0.5.0 --notes-file release-notes.md --verify-tag
```

## Publishing by hand

`./gradlew publishToMavenLocal` puts the artifacts in `~/.m2`. It is unrelated to a release.
`./gradlew publishToMavenCentral` uploads a deployment and deliberately does *not* release it, so an
accidental run from a laptop parks in the Portal rather than reaching partners.
