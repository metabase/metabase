import type { CreateHttpRequestEnvRequest } from "metabase-types/api";

export const createHttpRequestEnv = (details: CreateHttpRequestEnvRequest) =>
  cy.request("POST", "/api/http-request/env", details);
