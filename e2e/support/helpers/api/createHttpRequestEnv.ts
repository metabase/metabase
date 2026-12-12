import type { CreateHttpRequestEnvRequest } from "metabase-types/api";

export const createHttpRequestEnv = ({
  serviceId,
  ...details
}: CreateHttpRequestEnvRequest) =>
  cy.request("POST", `/api/ee/http-service/${serviceId}/env`, details);
