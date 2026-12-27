// A change of GitHub's settings is made by the owner at their own keyboard: never by a workflow, by an
// AI coding tool, or by a program that pipes the input. The same rule as in KS-Suite's
// scripts/sync-prod-secrets.mjs. It stops a mistake; it is no protection against somebody who wants
// to get around it.

/** Set by CI systems and by AI coding tools. */
const AUTOMATION = ["CI", "GITHUB_ACTIONS", "CONTINUOUS_INTEGRATION", "BUILD_NUMBER", "GITLAB_CI", "BUILDKITE", "CIRCLECI", "JENKINS_URL", "TF_BUILD", "TEAMCITY_VERSION",
  "CLAUDECODE", "CODEX_SANDBOX", "CODEX_THREAD_ID", "GEMINI_CLI", "CURSOR_AGENT", "ANTIGRAVITY_AGENT", "AI_AGENT"];

/** Why `--apply` is refused here, or null. */
export function applyRefused(env = process.env, isTTY = process.stdin.isTTY === true) {
  const auto = AUTOMATION.filter((k) => env[k]);
  if (auto.length) return `--apply is refused in an automated session (${auto.join(", ")} is set). The owner runs it by hand in their own Terminal.`;
  if (!isTTY) return "--apply is refused: the input is no terminal. The owner runs it by hand in their own Terminal.";
  return null;
}
