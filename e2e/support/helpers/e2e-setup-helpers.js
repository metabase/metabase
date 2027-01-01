import { resetWritableDb } from "./e2e-qa-databases-helpers";

export function snapshot(name) {
  cy.request("POST", `/api/testing/snapshot/${name}`);
}

/**
 *
 * @param { |
 * "blank" |
 * "setup" |
 * "without-models" |
 * "default" |
 * "embedding-sdk" |
 * "mongo-5" |
 * "postgres-12" |
 * "postgres-writable" |
 * "mysql-8" |
 * "mysql-writable" |
 * (string & {})
 * } name - A built-in snapshot, or one saved with `snapshot()`
 * @param {{ premiumEmbeddingToken?: string }} [options]
 */
export function restore(name = "default", options) {
  cy.log("Restore Data Set");

  // automatically reset the data db if this is a test that uses a writable db
  if (name.includes("-writable")) {
    const dbType = name.includes("postgres") ? "postgres" : "mysql";

    resetWritableDb({ type: dbType });
  }

  cy.request({
    method: "POST",
    url: "/api/testing/reset-throttlers",
    failOnStatusCode: false,
  });

  const premiumEmbeddingToken = options?.premiumEmbeddingToken;

  if (premiumEmbeddingToken) {
    // Use `log: false` and `failOnStatusCode: false` so Cypress never prints the
    // request body (or captures it in failure screenshots/videos) on restore errors.
    return cy
      .request({
        method: "POST",
        url: `/api/testing/restore/${name}`,
        body: { premium_embedding_token: premiumEmbeddingToken },
        log: false,
        failOnStatusCode: false,
        timeout: 60_000,
      })
      .then((response) => {
        if (response.status >= 200 && response.status < 300) {
          return cy.wrap(response, { log: false });
        }

        throw new Error(
          `Failed to restore snapshot "${name}": ` +
            `${response.status} ${JSON.stringify(response.body)}`,
        );
      });
  }

  return cy.request({
    method: "POST",
    url: `/api/testing/restore/${name}`,
    // the restore endpoint takes an app DB write lock, drops and reloads
    // everything, then re-syncs search; under CI load it can exceed the
    // default 30s responseTimeout (EMB-2363)
    timeout: 60_000,
  });
}
