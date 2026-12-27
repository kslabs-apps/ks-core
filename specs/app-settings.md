---
type: Specification
title: GitHub settings of the apps
description: The one list of the GitHub settings every KS-Suite app should have, the command that compares each app with it and says what differs, and how one app is changed to it.
tags: [github, settings, release, solo-mode]
---

# GitHub settings of the apps

The settings that decide how an app is released are in GitHub, one set for each repository. [`shared/app-settings.json`](../shared/app-settings.json) says what they should be: the common values once, and for an app only what differs, with its reason.

| Setting | Wanted for every app |
|---|---|
| Solo mode | `KS_RELEASE_MODE=solo`, and no reviewer on the environment `production` ([release workflow](release-workflow.md)). With `"solo": false`: no such variable, and the owner is the reviewer |
| `main` | Not deleted, no force push, and the check `ci-pass` from GitHub Actions required (`"check": false`: not required). Nobody may bypass it |
| Release tags | Never deleted or moved. Nobody may bypass it |
| `production` | Only from `main` and the release tags. These are in [`shared/release-secrets.json`](../shared/release-secrets.json), and are not repeated |
| Variables | Those the list names, for example `KS_BUILD_PLACE=own` |

Every app is in solo mode (owner, 2026-12-27). This repository is no app and is not in the list; its environment `production`, which holds only the token of `notify-apps.yml`, has no reviewer either (`solo-mode-switch.mjs`), so the apps hear of a new tag without a click. Secrets are not in this list: [Secrets](release-workflow.md#secrets) has their names, and `scripts/sync-prod-secrets.sh` of KS-Suite compares them.

## Compare
```bash
node typescript/tools/app-settings.mjs [--app <repo>]
```

It only reads, with the `gh` login of an admin (GitHub shows who may bypass a rule to nobody else). One line for each difference, and exit code 1 when there is one. It compares what a rule does, not how it is written: Potli Zip's tag rule `*-v*` is as good as the five names. It also asks what a release asks before it builds (`environment-check.mjs`), and whether the app's `ci.yml` really has a [`ci-pass`](suite-check.md) before `main` may require it.

## Change one app
Change the list first, by pull request, then, **only with the owner's yes**:

```bash
node typescript/tools/app-settings.mjs --app <repo> --apply
```

- One app at a time, and only by the owner in their own Terminal: `--apply` is refused in a workflow, in the session of an AI coding tool, and without a terminal (`owner-only.mjs`, the same rule as `sync-prod-secrets.mjs` of KS-Suite). The same holds for `solo-mode-switch.mjs --apply`.
- Each old value is printed before it is changed. To undo, put it back.
- The rules come first. The reviewer is taken away only when GitHub, asked again, shows that the rules are there (`soloProblems`). In the other direction the reviewer is back before solo mode ends.
- What it does not change it says, and then it changes nothing at all: a missing `ci.yml`, a rule, check or variable that is not on the list, a wait time, an environment that is missing or open to every branch.

`solo-mode-switch.mjs` does the last step and stays for switching one app quickly; the comparison then shows the difference to the list until the list is changed too.
