import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { match } from "ts-pattern";

import type {
  MockMode,
  Webhook,
  WebhookDelivery,
  WebhookId,
  WebhookListParams,
  WebhookListResponse,
  WebhookSortColumn,
} from "../types";

import { MOCK_DELIVERIES_BY_WEBHOOK_ID, MOCK_WEBHOOKS } from "./mock-data";

const FIRST_LOAD_DELAY_MS = 800;
const REFETCH_DELAY_MS = 250;
const DELIVERIES_DELAY_MS = 500;

const NO_WEBHOOKS: Webhook[] = [];

// PROTOTYPE: mocked
const MOCK_LIST_ERROR = {
  status: 500,
  data: { message: "Couldn't load webhooks. Try again in a few minutes." },
};

const getSortValue = (webhook: Webhook, column: WebhookSortColumn): string =>
  match(column)
    .with("name", () => webhook.name)
    .with("url", () => webhook.url)
    .with("creator_name", () => webhook.creator.common_name)
    .with("last_delivery", () => webhook.last_delivery?.at ?? "")
    .exhaustive();

// PROTOTYPE: mocked
// Searches, filters, sorts and pages the way the list endpoint would.
function listWebhooks(
  webhooks: Webhook[],
  params: WebhookListParams,
): WebhookListResponse {
  const query = params.query?.toLowerCase();
  const matching = webhooks.filter((webhook) => {
    const matchesQuery =
      query === undefined ||
      webhook.name.toLowerCase().includes(query) ||
      webhook.url.toLowerCase().includes(query);
    const matchesActive =
      params.active === undefined || webhook.active === params.active;
    const matchesLastDelivery =
      params.last_delivery_status === undefined ||
      webhook.last_delivery?.status === params.last_delivery_status;
    return matchesQuery && matchesActive && matchesLastDelivery;
  });

  const direction = params.sort_direction === "asc" ? 1 : -1;
  const sorted = [...matching].sort(
    (a, b) =>
      direction *
      getSortValue(a, params.sort_column).localeCompare(
        getSortValue(b, params.sort_column),
      ),
  );

  return {
    data: sorted.slice(params.offset, params.offset + params.limit),
    total: matching.length,
  };
}

type MockWebhooksResult = {
  /** `undefined` during the first load and when the list failed to load */
  data: WebhookListResponse | undefined;
  isLoading: boolean;
  isFetching: boolean;
  /** `undefined` unless the list failed to load */
  error: unknown;
  /** Looks a webhook up among all of them, not only the current page. */
  getWebhook: (id: WebhookId) => Webhook | undefined;
  setWebhookActive: (id: WebhookId, isActive: boolean) => void;
  deleteWebhooks: (ids: WebhookId[]) => void;
};

// PROTOTYPE: mocked
/**
 * Stands in for the webhook list query and its mutations until the backend
 * exists. `params` must keep its identity between renders while its values
 * are the same: a new object counts as a new request.
 */
export function useMockWebhooks(
  params: WebhookListParams,
  mockMode: MockMode | null,
): MockWebhooksResult {
  const [storedWebhooks, setStoredWebhooks] = useState(MOCK_WEBHOOKS);
  const webhooks = mockMode === "empty" ? NO_WEBHOOKS : storedWebhooks;
  const [loadedParams, setLoadedParams] = useState<WebhookListParams | null>(
    null,
  );
  const hasLoadedRef = useRef(false);

  useEffect(() => {
    const delayMs = hasLoadedRef.current
      ? REFETCH_DELAY_MS
      : FIRST_LOAD_DELAY_MS;
    const timeoutId = setTimeout(() => {
      hasLoadedRef.current = true;
      setLoadedParams(params);
    }, delayMs);
    return () => clearTimeout(timeoutId);
  }, [params]);

  const isLoading = loadedParams === null;
  const hasFailed = !isLoading && mockMode === "error";

  const data = useMemo(
    () =>
      loadedParams === null || hasFailed
        ? undefined
        : listWebhooks(webhooks, loadedParams),
    [webhooks, loadedParams, hasFailed],
  );

  const getWebhook = useCallback(
    (id: WebhookId) => webhooks.find((webhook) => webhook.id === id),
    [webhooks],
  );

  const setWebhookActive = useCallback((id: WebhookId, isActive: boolean) => {
    setStoredWebhooks((current) =>
      current.map((webhook) =>
        webhook.id === id ? { ...webhook, active: isActive } : webhook,
      ),
    );
  }, []);

  const deleteWebhooks = useCallback((ids: WebhookId[]) => {
    setStoredWebhooks((current) =>
      current.filter((webhook) => !ids.includes(webhook.id)),
    );
  }, []);

  return {
    data,
    isLoading,
    isFetching: loadedParams !== params,
    error: hasFailed ? MOCK_LIST_ERROR : undefined,
    getWebhook,
    setWebhookActive,
    deleteWebhooks,
  };
}

type MockWebhookDeliveriesResult = {
  /** Newest first. `undefined` while loading. */
  data: WebhookDelivery[] | undefined;
  isLoading: boolean;
};

// PROTOTYPE: mocked
export function useMockWebhookDeliveries(
  webhookId: WebhookId,
): MockWebhookDeliveriesResult {
  const [loadedWebhookId, setLoadedWebhookId] = useState<WebhookId | null>(
    null,
  );

  useEffect(() => {
    const timeoutId = setTimeout(
      () => setLoadedWebhookId(webhookId),
      DELIVERIES_DELAY_MS,
    );
    return () => clearTimeout(timeoutId);
  }, [webhookId]);

  const isLoading = loadedWebhookId !== webhookId;
  return {
    data: isLoading
      ? undefined
      : (MOCK_DELIVERIES_BY_WEBHOOK_ID.get(webhookId) ?? []),
    isLoading,
  };
}
