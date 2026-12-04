import type { CreateHttpRequestEnvRequest } from "metabase-types/api";

export const createHttpRequestEnv = (details: CreateHttpRequestEnvRequest) =>
  cy.request("POST", "/api/ee/http-request/env", details);
