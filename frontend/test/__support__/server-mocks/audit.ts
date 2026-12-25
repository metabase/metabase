import fetchMock, { type UserRouteConfig } from "fetch-mock";

import type {
  CardId,
  CollectionId,
  DashboardId,
  User,
} from "metabase-types/api";

const ANALYTICS_EXPORT_PATH = "path:/api/ee/audit-app/analytics-dev/export";

export interface AuditInfo {
  dashboard_overview: DashboardId;
  question_overview: CardId;
  custom_reports: CollectionId;
}

export const defaultAuditInfo: AuditInfo = {
  dashboard_overview: 201,
  question_overview: 202,
  custom_reports: 203,
};

export const setupAuditInfoEndpoint = ({
  auditInfo = defaultAuditInfo,
}: {
  auditInfo?: Partial<AuditInfo>;
} = {}) => {
  fetchMock.get("path:/api/ee/audit-app/user/audit-info", auditInfo);
};

export const setupAuditUnsubscribeEndpoint = (
  userId: User["id"],
  response?: UserRouteConfig,
) => {
  fetchMock.delete(
    `path:/api/ee/audit-app/user/${userId}/subscriptions`,
    response ?? 200,
  );
};

/**
 * Answers the analytics export with `body`. A promise holds the answer until
 * the test resolves it. With `filename`, the response names the file in its
 * `Content-Disposition` header.
 */
export const setupAnalyticsExportEndpoint = ({
  body = "tarball",
  filename,
}: {
  body?: string | Promise<string>;
  filename?: string;
} = {}) => {
  fetchMock.post(ANALYTICS_EXPORT_PATH, async () => ({
    body: await body,
    headers:
      filename != null
        ? { "Content-Disposition": `attachment; filename="${filename}"` }
        : {},
  }));
};

export const setupAnalyticsExportEndpointWithError = ({
  status = 500,
}: { status?: number } = {}) => {
  fetchMock.post(ANALYTICS_EXPORT_PATH, status);
};
