---
type: Specification
title: Releases built on our own computers
description: The shared tool that builds an app's Mac and Windows packages on the owner's Mac and Windows PC, the release-build.json each app gives it, what it checks, and what it keeps between builds.
tags: [release, build, mac, windows]
---

# Releases built on our own computers

Mac and Windows packages of a release are built on our own computers, not at GitHub (decision D111). GitHub's Linux still checks, signs the update list and publishes. The tool is `typescript/tools/release-build.mjs`; it came from one app's own script and knows no app now. It runs on the Mac and builds on the Windows PC over SSH at the same time. An app that has no `release-build.json` is not affected.

## Commands
Run from the app's checkout, with ks-core's tools from a checkout or from `node_modules`:

| Command | Does |
|---|---|
| `preflight` | Clean tree, commit pushed, power (mains, or a battery of 50 % and more), 20 GB free; with `--win-host` the PC's tools too (`windows-build-setup.ps1`, which changes nothing) |
| `rehearse --version X.Y.Z` | What a release does around its build, with stand-ins: signs a throw-away app with the real key, downloads the previous release, asks the updater, makes and checks the sums, signs them with a throw-away key, and runs the checks that follow publishing. Builds and publishes nothing. `--no-signing` leaves the keychain alone |
| `build --version X.Y.Z [--variant dev,prod]` | Both computers at once; DEV first, so the devices can test while production compiles |
| `warm-cache` | Compiles on the PC only, to fill the kept third-party code |
| `plan --version X.Y.Z` | Prints the steps |
| `record-status`, `check-pre-tag`, `upload-draft`, `verify-draft`, `check-workflows` | The way from the files to the draft release (below) |

## release-build.json
One file in the app's root. An unknown word in it stops the build. Every path in it is a plain one inside the repository: letters, digits, `_`, `-`, `.` and `/`, never `..` (the `.app` may have spaces). Such a value can end up in a path or a command on either computer.

- `app`, `repo`, `cargo.lock`, `cargo.manifest`, `cargo.config` (optional), `cargo.cleanOwn` (optional, default `true`; set `false` for library-only or Gradle-driven Rust builds with no root app crate), `renamedFrom` (optional).
- `submodules` (optional, default `false`): when `true`, exports git submodules pinned at the commit (recursively) into the clean archive for both Mac and Windows.
- `gradle` (optional): `{ "isolatedHome": true }` sets a dedicated per-app `GRADLE_USER_HOME` (refusing `~/.gradle`) on Mac and Windows; override with `--gradle-home` / `--win-gradle-home`.
- `files.mac` and `files.windows`: the package's name for `prod` and `dev`, with `{version}`. An app with one system leaves the other out.
- `mac.bundle` (`prod`, `dev`): where the steps leave the `.app` (either `{target}/...` or a path inside the repository). `mac.installed`: the released app in `/Applications`, whose certificate the new one must have. `mac.firstSigned` (optional): `{ "version", "previousVersion", "reason" }` — a one-version named exception allowing the first signed release when the installed `previousVersion` is genuinely ad hoc signed (never bypasses a real certificate or any other version).
- `target` (optional): the folder in the repository whose `release/` the app's packaging scripts read; it is linked to the real one during the build.
- `steps`: `prepare`, `compile`, `mac.bundle`, `mac.sign`, `mac.package`, `windows.package`. A step has `run` (a list of words, no shell), and may have `in` (a folder), `variant`, `platform`, `warm: false` (not when warming) and `rehearse: true` (a signing step that also works on a throw-away app).
- `beside` (optional, a `compile` step): the names of programs that the step makes and the app does not need while it compiles, for example `["voice.exe"]`. The step then runs at the same time as the app's own, see [Speed](#speed). An app without such programs leaves it out.
- Placeholders: `{version}`, `{variant}`, `{target}`, `{out}`, `{file}` (the package), `{bundle}` and, in `mac.sign` only, `{identity}` (the certificate's SHA-1; `-` for DEV).
- **Multiple desktop apps from one tag (`apps`):** instead of top-level `files`, `mac`, `steps` and `renamedFrom`, provide `"apps": [ ... ]` with two or more entries (sharing repo-level `repo`, `cargo`, `gradle`, `submodules` and `target`; optional top-level `app` sets the cache/folder name). Each entry defines `app` (slug), `name` (production display name), optional `fileInfix` (empty for the un-infixed app), `bundleId` (required for macOS), optional `former`, `renamedFrom`, `ownFilesSince`, `files`, `mac` and `steps`. Every `app`, `name`, `fileInfix`, `bundleId`, `mac.installed`, `mac.bundle` and generated package filename must be unique. `build` produces all apps into one `dist-<commit>` and one `SHA256SUMS` / `files-sha256`; `upload-draft` creates a single draft with all assets; `release-build.mjs desktop-apps` emits the JSON passed to `release-verify.mjs --apps` by `own-release-publish.yml` and `verify-installer`.

Examples (plain Cargo, Tauri, Gradle, and two-app Gradle) are in `typescript/test/own-build/`; the tests build with them.

## What is checked
- **Source:** always a clean export of the pushed commit, never the working folder.
- **Crates:** every downloaded file against `Cargo.lock` before each build, on both computers, in a Cargo folder of the app's own. The developer's `~/.cargo` is refused.
- **Signing:** the key lives in the keychain `ks-release` ([setup](../typescript/tools/setup-release-keychain.sh), by the owner only). It is unlocked after compiling, for the signing steps alone, with three tries for the password, and always locked again. A certificate that macOS lists twice counts once; two different ones stop the build, and so does one that is not the installed app's.
- **Package:** version and identity against the previous release, by `release-verify.mjs`. Files from the PC against the sums it wrote. Installing and starting stays with the device round.
- **The same tool on both computers:** the Mac sends its own copy along.

If one computer fails, the other finishes, and both results are reported. Each build prints one line `release-build metrics:` with the time of every step and of each computer, the time to send and fetch, the sizes of the packages and programs, whether kept code was found, and where it stopped, without a path or a user name.

## What is kept between builds
Decision D112. Only on the PC, in `C:/ks-release-target-cache/<app>`: compiled third-party crates, in one folder for each variant and each combination of `Cargo.lock`, compiler, Cargo settings, release profile and build steps. Any difference starts from zero. The app's own crates and those of our repositories are cleaned before every build, and so are packages of earlier versions. The two newest folders of a variant stay. The build folder itself is removed every time by the PC's own node (`remove-build-folder.mjs`): it checks the folder's name once more, takes away every link in it first, also one that leads nowhere, and never touches what is behind a link. PowerShell 5 would follow it. If that fails, the build says so and the folder stays. `--no-target-cache` builds from zero.

## Speed
The aim is a Windows build of less than 5 minutes. What helps, all without a setting unless it says so:

- **Both computers at once**, and DEV before production.
- **Kept third-party code** on the PC (above). `warm-cache` fills it before a release, for example after a change of `Cargo.lock`.
- **Programs beside the app** (`beside`): they compile at the same time as the app, in the folder `beside` of the same kept code, so that Cargo's lock never lets one wait for the other. They run with the lowest priority, so they get only the processor time that the app leaves. If one fails, the build stops after both have ended. Their files are then copied to the app's. On the Mac this also needs memory for two compilers; `"platform": "windows"` keeps it to the PC.
- **Crates are sent once.** After the PC has checked every crate against `Cargo.lock`, it writes that file's hash into its release Cargo folder. The next build with the same `Cargo.lock` does not send them again, but checks them again. Any doubt means that they are sent.
- `codegen-units` and the like belong into the app's own `Cargo.toml`.

## From the files to the release
1. `build` leaves `dist-<commit>` and `meta-<commit>` (`SHA256SUMS`, `files-sha256`, `build-meta.json`).
2. `record-status` writes the commit status `release-files`: the tree and the hash of the sums.
3. `upload-draft` makes the draft release, in place of an earlier draft of the tag. A published one is never touched, and two drafts of one tag stop it.
4. `check-pre-tag` says whether the device round passed for this very tree. A round is recorded only by `test-round.mjs`; this tool cannot write one.
5. After the tag, the app's release workflow calls `own-release-publish.yml` in place of its build jobs and `tauri-app-release-publish.yml`:

```yaml
  publish-own:
    needs: [version, approve, proofs]
    if: vars.KS_BUILD_PLACE == 'own'   # and the results of the three jobs, as for `publish`
    permissions:
      contents: write
      statuses: read
    secrets: inherit
    uses: kslabs-apps/ks-core/.github/workflows/own-release-publish.yml@release
    with:
      tag: ${{ needs.version.outputs.tag }}
      version: ${{ needs.version.outputs.version }}
      platform: ${{ needs.version.outputs.platform }}
      rehearsal: ${{ needs.version.outputs.rehearsal == 'true' }}
      ks-utility: ${{ needs.version.outputs.ks-utility }}
      notes: node scripts/release-notes.mjs "$KS_TAG" --own --ks-utility "$KS_UTILITY" > notes.md
```

| Job | Does | May write |
|---|---|---|
| `verify-draft` | The draft (`fetch-draft`), its sums, the status `release-files`, the updater, and the app's release notes. GitHub shows a draft only to a token that may write contents; the job has no secret | no use of it |
| `verify-windows` | Identity, install, start and uninstall on a clean Windows; optionally the app's own look (`windows-test`) | no |
| `publish` | Environment `production`: the draft is unchanged, the update signature (`attach-signature`), publishing (`publish-draft`), the check that the public release holds exactly the verified files and our signature, the download counts, and [the site](release-workflow.md#secrets) whenever the release is public. Runs no code of the app | the release |
| `rehearse` | With `rehearsal: true` only this job: `rehearse --at-github` and whether the site may be told. No draft, no key, nothing is published | no |

**The draft is addressed by its number.** GitHub lets several drafts have the same tag, and `gh release` with a tag picks one of them. `fetch-draft` looks the tag up once, stops if there is more than one draft, and keeps the number in `release.json`; from there on nothing asks by the tag's name. Directly before publishing, `publish-draft` checks again that this is the only draft of the tag, that it holds exactly the files of `SHA256SUMS` and our signature, and that the tag exists and is on the commit the run checked. Without a tag GitHub would make one itself.

**The status on the tagged commit is the last word.** Only when that commit has no `release-files` status is a parent with the same tree asked. A status on it that does not fit the draft stops the release.

A draft that fails stays, so the files can be looked at; nobody else sees it.

## Not proven yet
The tool was tested with stand-ins for cargo, SSH and the signing key, on macOS, Linux and a Windows runner. It has not built a real app yet. On the real PC only the removal of a build folder was tried (2026-12-26, a made-up folder with junctions). `own-release-publish.yml` has not run at all: publishing by number follows GitHub's documentation and was tested with a stand-in, and only the reading half was tried against GitHub. The script it came from has. An app moves to it with a DEV build first.
