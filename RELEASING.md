# Releasing apptor-push

The library is published to Maven Central as `com.apptorai:apptor-push` through the
[Central Portal](https://central.sonatype.com), by the `Release` workflow
(`.github/workflows/release.yml`) using the `com.vanniktech.maven.publish` plugin.

## One-time setup (a person with the accounts does this)

1. **Verify the namespace `com.apptorai` in the Central Portal.** Sign in at
   central.sonatype.com, add the namespace `com.apptorai`, and add the DNS TXT record it
   shows to the `apptorai.com` zone. Publishing fails until the namespace is verified.
   If we do not control `apptorai.com`, use the GitHub namespace `io.github.apptor-ai`
   instead (verified by creating a temporary public repo the portal names) and change
   the group in `apptor-push/build.gradle.kts` (`coordinates(...)`) and the README.
2. **Create a Central Portal user token** (Account → Generate User Token). It is a
   username/password pair, not the login password.
3. **Create a GPG signing key** for releases and publish its public half to a keyserver
   the portal checks (for example `gpg --keyserver keys.openpgp.org --send-keys <KEY_ID>`).
   Export the private key, ASCII-armored: `gpg --armor --export-secret-keys <KEY_ID>`.
4. **Add repository secrets** (Settings → Secrets and variables → Actions):

   | Secret | Value |
   |--------|-------|
   | `MAVEN_CENTRAL_USERNAME` | Central Portal user-token username |
   | `MAVEN_CENTRAL_PASSWORD` | Central Portal user-token password |
   | `SIGNING_KEY` | the ASCII-armored private key (whole block, BEGIN/END lines included) |
   | `SIGNING_KEY_PASSWORD` | the key's passphrase |

   The workflow passes them to Gradle as `ORG_GRADLE_PROJECT_mavenCentralUsername`,
   `..._mavenCentralPassword`, `..._signingInMemoryKey` and `..._signingInMemoryKeyPassword`.
   Never put them in `gradle.properties` or any committed file.

## Cutting a release

1. Set `VERSION_NAME` in `gradle.properties` (the only place the version lives) and the
   version in the README's Install snippet.
2. In `CHANGELOG.md`, rename the section to `## X.Y.Z` (drop "(unreleased)"). The
   workflow refuses a version whose section is missing or still marked unreleased, and
   uses that section as the GitHub Release notes.
3. Commit, merge to `main`, then tag and push: `git tag vX.Y.Z && git push origin vX.Y.Z`.
   The tag must equal `v` + `VERSION_NAME`, or the workflow stops before publishing.
4. The workflow lints and tests, signs and uploads to the Central Portal, releases the
   deployment, and creates the GitHub Release. Maven Central can take up to ~30 minutes
   to serve a new version after it is released.

For a dry run, start the workflow by hand (Actions → Release → Run workflow) with
`release_to_central` unticked: it uploads a deployment that waits in the Central Portal
(Deployments), where you can inspect it and then Publish or Drop it. No GitHub Release
is created for a manual run.

## Local checks

- `./gradlew :apptor-push:publishToMavenLocal` builds the AAR, sources and javadoc jars
  and the POM into `~/.m2/repository/com/apptorai/apptor-push/`. It needs no keys:
  artifacts are signed only when `signingInMemoryKey` is set.
- Maven Central versions are immutable: a released version cannot be replaced or deleted,
  only superseded by a new one.
