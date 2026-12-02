import fetchMock from "fetch-mock";

import type { Advisory, HealthCheck } from "metabase-types/api";

export const setupSecurityAdvisoriesEndpoint = (advisories: Advisory[]) => {
  fetchMock.get("path:/api/ee/security-center/advisories", {
    advisories,
    last_checked_at: null,
  });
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
