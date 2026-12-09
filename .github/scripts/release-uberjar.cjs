async function requireRecoveryCI(listWorkflowRuns, repo, sha, branch) {
  const { data } = await listWorkflowRuns({
    ...repo,
    workflow_id: "run-tests.yml",
    event: "push",
    head_sha: sha,
    branch,
    per_page: 1,
  });
  const [run] = data.workflow_runs;
  if (
    run?.status !== "completed" ||
    run.conclusion !== "success" ||
    run.event !== "push" ||
    run.head_sha !== sha ||
    run.head_branch !== branch ||
    run.head_repository?.full_name !== `${repo.owner}/${repo.repo}`
  ) {
    throw new Error(
      `Recovery requires a successful Run tests push for ${sha} on ${branch}. Re-run full CI or manually build the missing JARs. ${run?.html_url ?? ""}`,
    );
  }
}

module.exports = { requireRecoveryCI };
