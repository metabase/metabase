import type { CreateHttpRequestSecretRequest } from "metabase-types/api";

export const createHttpRequestSecret = (
  details: CreateHttpRequestSecretRequest,
) => cy.request("POST", "/api/ee/http-request/secret", details);
