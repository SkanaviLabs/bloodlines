# Publishing bloodlines to JetBrains Marketplace

## What is ready

| Item | Where |
| --- | --- |
| Name, description, change notes | `src/main/resources/META-INF/plugin.xml` |
| Icon (light and dark) | `src/main/resources/META-INF/pluginIcon*.svg` |
| Screenshots, 2560×1600, in upload order | `marketplace/screenshots/` |
| Sample project shown in the screenshots | `marketplace/demo/` |
| Signing and upload tasks | `build.gradle.kts`, reading the environment variables below |

## The listing

- The plugin is number 37719: <https://plugins.jetbrains.com/plugin/37719-bloodlines>.
- **Plugin ID** is `com.skanavi.bloodlines`. It can never change.
- **Source code link:** <https://github.com/SkanaviLabs/bloodlines>.
- The description comes from `plugin.xml` with each upload; screenshots are changed by hand on the plugin page.
- `marketplace/demo/src/problems.blood` does not compile, on purpose. Leave it out of the copy of the demo that is run
  for a screenshot. One test in `checkout_tests.blood` fails, also on purpose, to show the expected and actual values.
- The debugger screenshots stop `shop.cart.main` at line 23 of `checkout.blood`. The condition is `subtotal > 4000`.

## Releases

Merge a pull request that raises `version` in `build.gradle.kts`, with `<change-notes>` and a `CHANGELOG.md` section
for it. `.github/workflows/release.yml` checks, signs and uploads it without asking. To approve uploads by hand, add a
required reviewer to the `marketplace` environment. [docs/blood-releases.md](../docs/blood-releases.md) describes updates for new Blood releases.

The workflow reads these secrets of the `marketplace` environment
(**Settings | Environments | marketplace** in the repository):

| Secret | Value |
| --- | --- |
| `CERTIFICATE_CHAIN` | Contents of `chain.crt` |
| `PRIVATE_KEY` | Contents of `private.pem` |
| `PRIVATE_KEY_PASSWORD` | The password of that key |
| `PUBLISH_TOKEN` | A token from **My Tokens** in the Marketplace profile |

## Signing and uploading by hand

Create a signing key and certificate as described in
<https://plugins.jetbrains.com/docs/intellij/plugin-signing.html>, and a token under your Marketplace profile
(**My Tokens**). Keep them out of the repository.

```bash
export CERTIFICATE_CHAIN="$(cat chain.crt)"
```

```bash
export PRIVATE_KEY="$(cat private.pem)"
```

```bash
export PRIVATE_KEY_PASSWORD='…'
```

```bash
export PUBLISH_TOKEN='…'
```

```bash
./gradlew signPlugin
```

`./gradlew publishPlugin` signs and uploads a new version of a plugin that already exists on Marketplace.
Raise `version` in `build.gradle.kts` and update `<change-notes>` first.
