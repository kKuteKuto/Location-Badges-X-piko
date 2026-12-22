# X-Posed Patches for X
# EmptyExplorerpage Patches for X

Recommend version: 12.7.1

Add to Morphe Manager: https://morphe.software/add-source?github=kKuteKuto/Location-Badges-X-piko

## Features

- X-Posed Patches for X: please read from original's fork 💐
- EmptyExplorerpage Patches for X: Clean everything from search page 💥

## Patches

<!-- PATCHES_START EXPANDED -->
> **[v1.1.13](https://github.com/kKuteKuto/Location-Badges-X-piko/releases/tag/v1.1.13)**&nbsp;&nbsp;•&nbsp;&nbsp;`main`&nbsp;&nbsp;•&nbsp;&nbsp;2 patches total
<details open>
<summary>📦 NewX&nbsp;&nbsp;•&nbsp;&nbsp;2 patches</summary>
<br>

| 💊&nbsp;Patch | 📜&nbsp;Description | ⚙️&nbsp;Options |
|----------|----------------|-----------|
| [Account location badges](#account-location-badges) | Shows X-Posed style country badges next to names, in profile and chat headers, and highlights or hides posts from chosen countries, without reporting passive engagement with them. Data comes from the X-Posed community cache, falling back to X's "About this account". Tap a badge for account details and settings. Posts can be shared as images. |  |
| [Empty explore page](#empty-explore-page) | Explore page shows only the search bar (no trends, no Posts For You) |  |

</details>

<!-- PATCHES_END -->

## Building

Requires JDK 21, the Android SDK and a GitHub token with `read:packages` for Morphe's
Gradle plugin.

```sh
GITHUB_ACTOR=<user> GITHUB_TOKEN=$(gh auth token) ./gradlew :patches:buildAndroid
```

The bundle is written to `patches/build/libs/patches-<version>.mpp`. With Nix, `devenv shell`
provides the toolchain and token. Unit tests for the filter logic run with
`./gradlew :extensions:extension:testDebugUnitTest`. How the patch finds and hooks X's code is
described in [docs/HOOKS.md](docs/HOOKS.md).

The country, region and language tables in `CountryData.java` are generated from an X-Posed
checkout with `node tools/generate-country-data.mjs <checkout>`.

## Credits

Built on [X-Posed](https://github.com/xaitax/x-account-location-device) by Alexander Hagenah
(MIT): badge design, country, region and language tables, the filter rules and their matching,
icons and the community cache. The settings icons are [Lucide](https://lucide.dev) icons (ISC),
as X-Posed uses them. Ported from
[xposed-patches](https://github.com/AetherMagee/xposed-patches) by AetherMagee (GPLv3), which
supplies the extension and the patch structure. Project setup and release tooling come from the
[Morphe patches template](https://github.com/MorpheApp/morphe-patches-template). Follows the
approach of [piko](https://github.com/crimera/piko) for NewX. This project is not affiliated
with X-Posed, X Corp. or Morphe. Details are in [NOTICE](NOTICE).

## License

GPLv3, see [LICENSE](LICENSE) and [NOTICE](NOTICE).
