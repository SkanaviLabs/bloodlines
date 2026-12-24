# Publishing bloodlines to JetBrains Marketplace

## What is ready

| Item | Where |
| --- | --- |
| Name, description, change notes | `src/main/resources/META-INF/plugin.xml` |
| Icon (light and dark) | `src/main/resources/META-INF/pluginIcon*.svg` |
| Screenshots, 2560×1600, in upload order | `marketplace/screenshots/` |
| Sample project shown in the screenshots | `marketplace/demo/` |
| Signing and upload tasks | `build.gradle.kts`, reading the environment variables below |

## Decide before the first upload

- **Plugin ID** is `com.skanavi.bloodlines`. It can never change after the first upload.
- **Source code link.** The listing says the plugin is open source, so Marketplace asks for the repository URL:
  <https://github.com/SkanaviLabs/bloodlines>.
- **Vendor profile.** `AI Security Engineering LLC d/b/a Skanavi Labs` needs a Marketplace vendor profile with a website and a
  contact email.

## First upload (by hand)

1. Build and check:

   ```bash
   ./gradlew test buildPlugin verifyPluginProjectConfiguration verifyPluginStructure verifyPlugin
   ```

2. Sign in at <https://plugins.jetbrains.com>, choose **Add new plugin**, and upload
   `build/distributions/bloodlines-1.02.zip`. Pick the license (Apache 2.0), the tag **Languages** and the
   source URL.
3. On the plugin page, add the screenshots from `marketplace/screenshots/`.
4. Submit for review.

## Signing and later releases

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
