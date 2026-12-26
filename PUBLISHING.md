# Publishing

Releases go to Maven Central (Central Portal) through `com.vanniktech.maven.publish` and
`.github/workflows/release.yml`, which runs on `v*` tags.

Artifacts: `io.github.happyx94:ratehdr-core`, `ratehdr-okhttp`.

## Repository secrets

| Secret | Value |
| --- | --- |
| `MAVEN_CENTRAL_USERNAME` | Central Portal user-token username |
| `MAVEN_CENTRAL_PASSWORD` | Central Portal user-token password |
| `SIGNING_KEY` | ASCII-armored private GPG key |
| `SIGNING_KEY_PASSWORD` | its passphrase |

The workflow skips publishing when any of them is missing.

## Release

1. Update `CHANGELOG.md` and the version in README.
2. `git tag v0.1.0 && git push origin v0.1.0`. The version comes from the tag.
3. The workflow builds, tests and runs `publishAndReleaseToMavenCentral`. Artifacts show up on Maven Central
   after the portal finishes validation, usually within an hour.

## Local check

```bash
./gradlew publishToMavenLocal -PsigningInMemoryKey="$(cat key.asc)" -PsigningInMemoryKeyPassword=...
```
