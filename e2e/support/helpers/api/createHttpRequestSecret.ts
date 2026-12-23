import type { CreateHttpRequestSecretRequest } from "metabase-types/api";

export const createHttpRequestSecret = ({
  serviceId,
  ...details
}: CreateHttpRequestSecretRequest) =>
  cy.request("POST", `/api/ee/http-service/${serviceId}/secret`, details);
