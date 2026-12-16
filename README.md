# Zangetsu Extensions (source)

Personal anime extension source repo for the Zangetsu app (Aniyomi-compatible).

## Extensions

Starter pack, trimmed from the upstream
[yuzono/anime-extensions](https://github.com/yuzono/anime-extensions) project
with its Apache License 2.0 and credits intact (see `LICENSE`):

- Anikoto, AnimePahe, AniZone, AnimeOnsen, AnimeKai (Kotokai)

Custom extensions written for this repo:

- **ANV** (anv.to) - catalog via a documented public wrapper; streaming is
  unverified and may not play yet.
- **MovieBox** (themoviebox.xyz) - anime plus movie/TV, **free content only**.
  Premium/VIP-locked content is hidden or refused; nothing is unlocked.

AniLight (anilight.live) is intentionally not published: its playback is
behind Turnstile session gating, which this repo does not bypass. Its
Anikoto/AnimePahe backends are already covered by the starter pack.

## Install in Zangetsu

Settings > Browse > Anime extension repos > add:

```
https://raw.githubusercontent.com/tabib4085-spec/zangetsu-anime-repo/repo/index.min.json
```

Builds run in the distribution repo
[tabib4085-spec/zangetsu-anime-repo](https://github.com/tabib4085-spec/zangetsu-anime-repo),
which checks out this repo, builds the APKs, and publishes `apk/`, `icon/`,
`index.min.json` and `repo.json` to its `repo` branch.

## Signing

Without secrets, extensions are debug-signed (updates may need a reinstall).
For stable release signing, the repo owner adds these secrets himself in
**zangetsu-anime-repo > Settings > Secrets and variables > Actions**
(never share them in chat):

- `SIGNING_KEY` - base64 of the keystore file
- `KEY_STORE_PASSWORD`
- `ALIAS`
- `KEY_PASSWORD`

## Credits

- Upstream extension code, build logic and starter-pack modules:
  yuzono/anime-extensions and its contributors, Apache License 2.0.
- MovieBox API shape documented by faisaljs/Moviebox-API (MIT); no code copied.
- ANV catalog wrapper: Shirayuki public API documentation; no code copied.
