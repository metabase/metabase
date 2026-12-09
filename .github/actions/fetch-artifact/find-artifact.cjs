async function findArtifact(github, repo, name) {
  let expired;
  for (let page = 1; ; page++) {
    // Octokit's pagination iterator converts HTTP 409 into an empty page.
    const { data, headers } = await github.rest.actions.listArtifactsForRepo({
      ...repo,
      name,
      page,
      per_page: 30,
    });
    for (const artifact of data.artifacts) {
      if (artifact.name !== name) continue;
      if (!artifact.expired) return artifact;
      expired ??= artifact;
    }
    if (!headers.link?.includes('rel="next"')) return expired;
  }
}

module.exports = { findArtifact };
