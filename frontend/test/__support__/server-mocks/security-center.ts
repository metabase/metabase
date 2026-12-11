import fetchMock from "fetch-mock";

import type {
  AcknowledgeAdvisoriesResponse,
  AcknowledgeAdvisoryResponse,
  Advisory,
  AdvisoryId,
  HealthCheck,
  ListAdvisoriesResponse,
} from "metabase-types/api";

const ADVISORIES_PATH = "path:/api/ee/security-center/advisories";
const ADVISORIES_ROUTE_NAME = "security-advisories-list";

/**
 * Serves the advisory list. A later call replaces the list, so a test can
 * change what the next refetch returns.
 */
export const setupSecurityAdvisoriesEndpoint = (
  advisories: Advisory[],
  syncStatus: Partial<Omit<ListAdvisoriesResponse, "advisories">> = {},
) => {
  fetchMock.removeRoute(ADVISORIES_ROUTE_NAME);
  fetchMock.get(
    ADVISORIES_PATH,
    { advisories, last_checked_at: null, ...syncStatus },
    { name: ADVISORIES_ROUTE_NAME },
  );
};

export const setupAcknowledgeAdvisoryEndpoint = (
  advisoryId: AdvisoryId,
  response: AcknowledgeAdvisoryResponse,
) => {
  fetchMock.post(`${ADVISORIES_PATH}/${advisoryId}/acknowledge`, response);
};

export const setupAcknowledgeAdvisoriesEndpoint = (
  response: AcknowledgeAdvisoriesResponse,
) => {
  fetchMock.post(`${ADVISORIES_PATH}/acknowledge`, response);
};

export const setupSyncSecurityAdvisoriesEndpoint = () => {
  fetchMock.post(`${ADVISORIES_PATH}/sync`, 200);
};

export const setupSecurityAdvisoriesErrorEndpoint = () => {
  fetchMock.get("path:/api/ee/security-center/advisories", { status: 500 });
};

type HealthChecksEndpointOpts = {
  refreshing?: boolean;
};

export const setupHealthChecksEndpoint = (
  checks: HealthCheck[],
  { refreshing = false }: HealthChecksEndpointOpts = {},
) => {
  fetchMock.removeRoute("health-checks-list");
  fetchMock.get(
    "path:/api/ee/security-center/health-checks",
    { checks, refreshing },
    { name: "health-checks-list" },
  );
};

export const setupHealthChecksErrorEndpoint = () => {
  fetchMock.get("path:/api/ee/security-center/health-checks", { status: 500 });
};

export const setupRecheckHealthChecksEndpoint = (
  checks: HealthCheck[],
  { refreshing = false }: HealthChecksEndpointOpts = {},
) => {
  fetchMock.post("path:/api/ee/security-center/health-checks/recheck", {
    checks,
    refreshing,
  });
};

export const setupRecheckHealthChecksErrorEndpoint = () => {
  fetchMock.post("path:/api/ee/security-center/health-checks/recheck", {
    status: 500,
  });
};
