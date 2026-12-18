import type { CreateHttpRequestVariableRequest } from "metabase-types/api";

export const createHttpRequestVariable = ({
  serviceId,
  ...details
}: CreateHttpRequestVariableRequest) =>
  cy.request("POST", `/api/ee/http-service/${serviceId}/variable`, details);
