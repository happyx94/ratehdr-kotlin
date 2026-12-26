# Publishing

Releases go to Maven Central (Central Portal) through `com.vanniktech.maven.publish`. The upload itself runs
from a separate release repository that holds the Central token and the signing key for all
`io.github.happyx94` libraries, so this repository needs no publishing secrets.

Artifacts: `io.github.happyx94:ratehdr-core`, `ratehdr-okhttp`.

## Release

1. Update `CHANGELOG.md` and the version in README.
2. Push an annotated tag: `git tag -a v0.1.0 -m v0.1.0 && git push origin v0.1.0`. The version comes from the tag.
3. Run the release repository's `publish` workflow with `repo=ratehdr-kotlin` and `tag=v0.1.0`. It checks out
   the tag, builds, tests and runs `publishAndReleaseToMavenCentral`. Artifacts show up on Maven Central after
   the portal finishes validation.

## Local check

```bash
./gradlew publishToMavenLocal
```

Signing is skipped when no `signingInMemoryKey` property is set.
