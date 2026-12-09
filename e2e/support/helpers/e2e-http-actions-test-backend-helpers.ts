/**
 * The fake third-party backend that HTTP actions call, as the
 * `startHttpActionsTestBackend` task runs it, and the fixtures that use it.
 */
import type { HttpService } from "metabase-types/api";

import type { LoggedRequest } from "../http-actions-test-backend/server";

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

export const REQUEST_DISCOUNT_ENTITY_ID = "2cfpNUk0Pb5sItOz4jVAg";

/** The entity id of the CRM service of `services/crm.yaml`, which the fixture actions call. */
export const HTTP_ACTIONS_CRM_SERVICE_ENTITY_ID = "crmservicehttpaction1";

const PROJECT_ROOT = Cypress.config("projectRoot");

/** Starts it with an empty request log, signing identity with the e2e JWT secret. */
export const launchHttpActionsTestBackend = () =>
  cy.task("startHttpActionsTestBackend", {
    jwtSharedSecret: JWT_SHARED_SECRET,
  });

export const shutdownHttpActionsTestBackend = () =>
  cy.task("stopHttpActionsTestBackend");

/**
 * Sets the secret and the env value of the synced CRM service, which the fixture actions use to reach its CRM. The
 * service comes with [[syncHttpActionsRepository]].
 */
export function createHttpActionsCrmValues() {
  cy.request<HttpService[]>("GET", "/api/ee/http-service").then(
    ({ body: services }) => {
      const service = services.find(
        ({ entity_id }) => entity_id === HTTP_ACTIONS_CRM_SERVICE_ENTITY_ID,
      );
      if (service === undefined) {
        throw new Error("The CRM service isn't synced yet");
      }
      createHttpRequestSecret({
        serviceId: service.id,
        name: "crm_api_token",
        value: HTTP_ACTIONS_CRM_API_TOKEN,
        allowed_hosts: [HTTP_ACTIONS_TEST_BACKEND_URL],
      });
      createHttpRequestEnv({
        serviceId: service.id,
        name: "crm_base_url",
        value: HTTP_ACTIONS_TEST_BACKEND_URL,
      });
    },
  );
}

/**
 * Syncs the Deal desk app, the CRM service, and the app's actions that call the test backend, into the instance,
 * read-only unless `syncType` says otherwise.
 */
export function syncHttpActionsRepository({
  message,
  syncType = "read-only",
}: {
  message: string;
  syncType?: "read-only" | "read-write";
}) {
  setupGitSync();
  copyDataAppsFixture(
    `${PROJECT_ROOT}/e2e/support/assets/data-apps/repositories/http-actions`,
  );
  cy.task("copyDirectory", {
    source: `${PROJECT_ROOT}/e2e/support/http-actions-test-backend/services`,
    destination: `${LOCAL_GIT_PATH}/services`,
  });
  cy.task("copyDirectory", {
    source: `${PROJECT_ROOT}/e2e/support/http-actions-test-backend/data_actions`,
    destination: `${LOCAL_GIT_PATH}/collections/data_apps/data_app__deal_desk`,
  });
  commitToRepo(message);
  configureGitAndPullChanges(syncType);
}

/** The requests it got since the task started it, oldest first, of `method` and `path` when given. */
export function getHttpActionsTestBackendRequests({
  method,
  path,
}: { method?: string; path?: string } = {}): Cypress.Chainable<
  LoggedRequest[]
> {
  return cy
    .request<LoggedRequest[]>(`${HTTP_ACTIONS_TEST_BACKEND_URL}/__requests`)
    .its("body")
    .then((log) =>
      log.filter(
        (request) =>
          (method === undefined || request.method === method) &&
          (path === undefined || request.path === path),
      ),
    );
}
