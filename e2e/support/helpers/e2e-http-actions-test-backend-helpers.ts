/**
 * The fake third-party backend that HTTP actions call, as the
 * `startHttpActionsTestBackend` task runs it, and the fixtures that use it.
 */
import { createHttpRequestEnv, createHttpRequestSecret } from "./api";
import { copyDataAppsFixture } from "./e2e-data-app-helpers";
import { JWT_SHARED_SECRET } from "./e2e-jwt-helpers";
import {
  LOCAL_GIT_PATH,
  commitToRepo,
  configureGitAndPullChanges,
  setupGitSync,
} from "./e2e-remote-sync-helpers";

// It listens on 127.0.0.1 only, where `localhost` may resolve to ::1.
export const HTTP_ACTIONS_TEST_BACKEND_URL = "http://127.0.0.1:4600";

/** The Bearer token its CRM endpoints accept. */
export const HTTP_ACTIONS_CRM_API_TOKEN = "crm-test-token";

/** A Slack bot token, which the echo endpoint takes in Slack's place. */
export const HTTP_ACTIONS_SLACK_BOT_TOKEN = "xoxb-test-token";

/** The Slack channel the fixtures post to. */
export const HTTP_ACTIONS_SLACK_CHANNEL = "C0123456789";

/** The HTTP actions that call its endpoints, for a synced repository's `actions/`. */
export const HTTP_ACTIONS_TEST_BACKEND_ACTIONS = `${Cypress.config("projectRoot")}/e2e/support/http-actions-test-backend/actions`;

/** The fixture repository of the Discounts app, which lists requestDiscount. */
export const HTTP_ACTIONS_DISCOUNTS_REPOSITORY = `${Cypress.config("projectRoot")}/e2e/support/assets/data-apps-http-actions`;

export const REQUEST_DISCOUNT_ENTITY_ID = "2cfpNUk0Pb5sItOz4jVAg";

/** A request in its log: `claims` is there when the identity is valid, `reason` when it's invalid. */
export type HttpActionsTestBackendRequest = {
  id: number;
  at: string;
  method: string;
  path: string;
  query: Record<string, string | string[]>;
  headers: Record<string, string | string[] | undefined>;
  body: string;
  bodyTruncated: boolean;
  identity: {
    status: "absent" | "valid" | "invalid";
    claims?: Record<string, unknown>;
    reason?: string;
  };
  status: number;
};

/** Starts it with an empty request log, signing identity with the e2e JWT secret. */
export const launchHttpActionsTestBackend = () =>
  cy.task("startHttpActionsTestBackend", {
    jwtSharedSecret: JWT_SHARED_SECRET,
  });

export const shutdownHttpActionsTestBackend = () =>
  cy.task("stopHttpActionsTestBackend");

/** Creates the secret and the env value that the fixture actions use to reach its CRM. */
export function createHttpActionsCrmValues() {
  createHttpRequestSecret({
    name: "crm_api_token",
    value: HTTP_ACTIONS_CRM_API_TOKEN,
    allowed_hosts: [HTTP_ACTIONS_TEST_BACKEND_URL],
  });
  createHttpRequestEnv({
    name: "crm_base_url",
    value: HTTP_ACTIONS_TEST_BACKEND_URL,
  });
}

/**
 * Syncs the fixture repositories, and the actions that call the test backend,
 * into the instance, read-only unless `syncType` says otherwise.
 */
export function syncHttpActionsRepositories({
  repositories = [HTTP_ACTIONS_DISCOUNTS_REPOSITORY],
  message,
  syncType = "read-only",
}: {
  repositories?: string[];
  message: string;
  syncType?: "read-only" | "read-write";
}) {
  setupGitSync();
  repositories.forEach((repository) => copyDataAppsFixture(repository));
  cy.task("copyDirectory", {
    source: HTTP_ACTIONS_TEST_BACKEND_ACTIONS,
    destination: `${LOCAL_GIT_PATH}/actions`,
  });
  commitToRepo(message);
  configureGitAndPullChanges(syncType);
}

/** The requests it got since the task started it, oldest first, of `method` and `path` when given. */
export function getHttpActionsTestBackendRequests({
  method,
  path,
}: { method?: string; path?: string } = {}): Cypress.Chainable<
  HttpActionsTestBackendRequest[]
> {
  return cy
    .request<HttpActionsTestBackendRequest[]>(
      `${HTTP_ACTIONS_TEST_BACKEND_URL}/__requests`,
    )
    .its("body")
    .then((log) =>
      log.filter(
        (request) =>
          (method === undefined || request.method === method) &&
          (path === undefined || request.path === path),
      ),
    );
}
