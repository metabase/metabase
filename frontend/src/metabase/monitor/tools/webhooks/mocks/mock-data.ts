import _ from "underscore";

import { dayjs } from "metabase/dayjs";

import type {
  Webhook,
  WebhookCreator,
  WebhookDelivery,
  WebhookId,
} from "../types";

// PROTOTYPE: mocked
const CREATORS = {
  ines: {
    id: 1,
    common_name: "Inés Navarro",
    email: "ines.navarro@example.com",
    is_active: true,
  },
  tomasz: {
    id: 2,
    common_name: "Tomasz Kowalski",
    email: "tomasz.kowalski@example.com",
    is_active: true,
  },
  priya: {
    id: 3,
    common_name: "Priya Raman",
    email: "priya.raman@example.com",
    is_active: true,
  },
  marcus: {
    id: 4,
    common_name: "Marcus Oyelaran",
    email: "marcus.oyelaran@example.com",
    is_active: true,
  },
  hannah: {
    id: 5,
    common_name: "Hannah Lindqvist",
    email: "hannah.lindqvist@example.com",
    is_active: false,
  },
} satisfies Record<string, WebhookCreator>;

// PROTOTYPE: mocked
const FAILURES = {
  serverError: "Destination responded with 500 Internal Server Error",
  notFound: "Destination responded with 404 Not Found",
  unauthorized: "Destination responded with 401 Unauthorized",
  rateLimited: "Destination responded with 429 Too Many Requests",
  timeout: "Request timed out after 10 seconds",
  unknownHost: "Couldn't resolve the destination host",
  expiredCertificate: "The destination's TLS certificate has expired",
} satisfies Record<string, string>;

type WebhookSeed = {
  name: string;
  url: string;
  creator: keyof typeof CREATORS;
  active: boolean;
  createdDaysAgo: number;
  /** `null` for a webhook that has never fired */
  lastFiredMinutesAgo: number | null;
  /** Set when the most recent deliveries failed */
  failure?: keyof typeof FAILURES;
};

// PROTOTYPE: mocked
const WEBHOOK_SEEDS: WebhookSeed[] = [
  {
    name: "PagerDuty incident trigger",
    url: "https://events.pagerduty.example/v2/enqueue",
    creator: "tomasz",
    active: true,
    createdDaysAgo: 412,
    lastFiredMinutesAgo: 4,
  },
  {
    name: "Data alerts chat relay",
    url: "https://chat-relay.acme.example/hooks/data-alerts",
    creator: "ines",
    active: true,
    createdDaysAgo: 388,
    lastFiredMinutesAgo: 12,
  },
  {
    name: "Revenue dashboard to Zapier",
    url: "https://hooks.zapier.example/hooks/catch/481516/b2mq7x",
    creator: "priya",
    active: true,
    createdDaysAgo: 301,
    lastFiredMinutesAgo: 31,
    failure: "rateLimited",
  },
  {
    name: "Salesforce opportunity sync",
    url: "https://integrations.acme.example/salesforce/opportunities",
    creator: "marcus",
    active: true,
    createdDaysAgo: 290,
    lastFiredMinutesAgo: 47,
  },
  {
    name: "Churn risk to HubSpot",
    url: "https://api.hubspot.example/automation/v4/webhook-triggers/2342/churn-risk-score-updated",
    creator: "priya",
    active: true,
    createdDaysAgo: 274,
    lastFiredMinutesAgo: 58,
    failure: "unauthorized",
  },
  {
    name: "Inventory low-stock alert",
    url: "https://ops.acme.example/webhooks/inventory/low-stock",
    creator: "tomasz",
    active: true,
    createdDaysAgo: 260,
    lastFiredMinutesAgo: 95,
  },
  {
    name: "Finance month-end close",
    url: "https://finance.acme.example/api/hooks/month-end",
    creator: "hannah",
    active: false,
    createdDaysAgo: 251,
    lastFiredMinutesAgo: 15_840,
  },
  {
    name: "Jira ticket for failed ETL runs",
    url: "https://acme.atlassian.example/rest/webhooks/1.0/etl-failures",
    creator: "tomasz",
    active: true,
    createdDaysAgo: 240,
    lastFiredMinutesAgo: 130,
  },
  {
    name: "Opsgenie on-call escalation",
    url: "https://api.opsgenie.example/v2/alerts",
    creator: "marcus",
    active: true,
    createdDaysAgo: 233,
    lastFiredMinutesAgo: 188,
    failure: "timeout",
  },
  {
    name: "Customer health score export",
    url: "https://cs.acme.example/hooks/health-score",
    creator: "ines",
    active: true,
    createdDaysAgo: 219,
    lastFiredMinutesAgo: 240,
  },
  {
    name: "Marketing attribution refresh",
    url: "https://marketing.acme.example/api/v2/attribution/refresh",
    creator: "priya",
    active: true,
    createdDaysAgo: 204,
    lastFiredMinutesAgo: 305,
  },
  {
    name: "Daily signups to Discord",
    url: "https://discord.example/api/webhooks/991742/daily-signups",
    creator: "ines",
    active: true,
    createdDaysAgo: 198,
    lastFiredMinutesAgo: 410,
  },
  {
    name: "Fraud review queue",
    url: "https://risk.acme.example/queue/webhooks/fraud-review",
    creator: "marcus",
    active: true,
    createdDaysAgo: 187,
    lastFiredMinutesAgo: 520,
    failure: "serverError",
  },
  {
    name: "Warehouse freshness check",
    url: "https://data-platform.acme.example/hooks/freshness",
    creator: "tomasz",
    active: true,
    createdDaysAgo: 176,
    lastFiredMinutesAgo: 615,
  },
  {
    name: "Support SLA breach notifier",
    url: "https://support.acme.example/integrations/sla-breach",
    creator: "hannah",
    active: true,
    createdDaysAgo: 170,
    lastFiredMinutesAgo: 742,
  },
  {
    name: "Weekly KPI digest to Teams",
    url: "https://acme.webhook.office.example/webhookb2/7c1d9e/IncomingWebhook/kpi-digest",
    creator: "priya",
    active: true,
    createdDaysAgo: 162,
    lastFiredMinutesAgo: 1_480,
  },
  {
    name: "Staging smoke test",
    url: "https://staging.acme.example/hooks/smoke-test",
    creator: "tomasz",
    active: false,
    createdDaysAgo: 150,
    lastFiredMinutesAgo: null,
  },
  {
    name: "Legacy CRM sync (v1)",
    url: "https://crm-v1.acme.example/sync/accounts",
    creator: "hannah",
    active: false,
    createdDaysAgo: 640,
    lastFiredMinutesAgo: 43_200,
    failure: "notFound",
  },
  {
    name: "Billing anomaly detector",
    url: "https://billing.acme.example/v1/anomalies/ingest",
    creator: "marcus",
    active: true,
    createdDaysAgo: 141,
    lastFiredMinutesAgo: 1_620,
  },
  {
    name: "Shipment delay alerts",
    url: "https://logistics.acme.example/webhooks/shipment-delays",
    creator: "ines",
    active: true,
    createdDaysAgo: 133,
    lastFiredMinutesAgo: 1_910,
  },
  {
    name: "NPS responses to Airtable",
    url: "https://hooks.airtable.example/workflows/v1/genericWebhook/appQ4n8/nps",
    creator: "priya",
    active: true,
    createdDaysAgo: 120,
    lastFiredMinutesAgo: 2_870,
  },
  {
    name: "Sales leaderboard display",
    url: "https://office-displays.acme.example/api/boards/sales/refresh",
    creator: "marcus",
    active: false,
    createdDaysAgo: 111,
    lastFiredMinutesAgo: 20_160,
  },
  {
    name: "Partner API usage report",
    url: "https://partners.acme.example/reports/api-usage",
    creator: "tomasz",
    active: true,
    createdDaysAgo: 98,
    lastFiredMinutesAgo: 3_105,
    failure: "expiredCertificate",
  },
  {
    name: "Refund spike alert",
    url: "https://payments.acme.example/hooks/refund-spike",
    creator: "ines",
    active: true,
    createdDaysAgo: 90,
    lastFiredMinutesAgo: 4_320,
  },
  {
    name: "Experiment results to Notion",
    url: "https://api.notion.example/v1/webhooks/experiments",
    creator: "priya",
    active: true,
    createdDaysAgo: 77,
    lastFiredMinutesAgo: 5_760,
  },
  {
    name: "Customer onboarding tracker",
    url: "https://onboarding.acme.example/hooks/progress",
    creator: "hannah",
    active: false,
    createdDaysAgo: 70,
    lastFiredMinutesAgo: 8_640,
    failure: "unknownHost",
  },
  {
    name: "Security audit log forwarder",
    url: "https://siem.acme.example/collector/audit-events",
    creator: "marcus",
    active: true,
    createdDaysAgo: 61,
    lastFiredMinutesAgo: 2,
  },
  {
    name: "Product usage to Segment",
    url: "https://api.segment.example/v1/track",
    creator: "ines",
    active: true,
    createdDaysAgo: 48,
    lastFiredMinutesAgo: 22,
  },
  {
    name: "Quarterly board metrics",
    url: "https://board-portal.acme.example/api/metrics/upload",
    creator: "priya",
    active: false,
    createdDaysAgo: 35,
    lastFiredMinutesAgo: 50_400,
  },
  {
    name: "Datadog custom events",
    url: "https://api.datadoghq.example/api/v1/events",
    creator: "tomasz",
    active: true,
    createdDaysAgo: 21,
    lastFiredMinutesAgo: 76,
  },
  {
    name: "Order fulfillment workflow",
    url: "https://n8n.acme.example/webhook/order-fulfillment",
    creator: "marcus",
    active: true,
    createdDaysAgo: 9,
    lastFiredMinutesAgo: 164,
    failure: "serverError",
  },
  {
    name: "Test webhook",
    url: "https://webhook-test.acme.example/inbox/4f6a",
    creator: "ines",
    active: true,
    createdDaysAgo: 1,
    lastFiredMinutesAgo: null,
  },
];

const MIN_DELIVERY_COUNT = 3;
const DELIVERY_COUNT_SPREAD = 8;
const DELIVERY_INTERVALS_MINUTES = [15, 60, 180, 1_440];
const MAX_FAILING_STREAK = 4;
const OCCASIONAL_FAILURE_PERIOD = 6;
const DELIVERY_ID_MULTIPLIER = 1_000;

const now = dayjs();

function getDeliveryError(
  seed: WebhookSeed,
  webhookId: WebhookId,
  index: number,
): string | null {
  const failingStreak = 1 + (webhookId % MAX_FAILING_STREAK);
  if (seed.failure !== undefined) {
    return index < failingStreak ? FAILURES[seed.failure] : null;
  }
  const isOccasionalFailure =
    index > 0 && (webhookId + index) % OCCASIONAL_FAILURE_PERIOD === 0;
  return isOccasionalFailure ? FAILURES.serverError : null;
}

/** Newest first. Empty for a webhook that has never fired. */
function createDeliveries(
  seed: WebhookSeed,
  webhookId: WebhookId,
): WebhookDelivery[] {
  const { lastFiredMinutesAgo } = seed;
  if (lastFiredMinutesAgo === null) {
    return [];
  }
  const count = MIN_DELIVERY_COUNT + (webhookId % DELIVERY_COUNT_SPREAD);
  const intervalMinutes =
    DELIVERY_INTERVALS_MINUTES[webhookId % DELIVERY_INTERVALS_MINUTES.length];

  return _.times(count, (index): WebhookDelivery => {
    const error = getDeliveryError(seed, webhookId, index);
    return {
      id: webhookId * DELIVERY_ID_MULTIPLIER + index,
      at: now
        .subtract(lastFiredMinutesAgo + index * intervalMinutes, "minute")
        .toISOString(),
      status: error === null ? "successful" : "failing",
      error,
    };
  });
}

// PROTOTYPE: mocked
export const MOCK_DELIVERIES_BY_WEBHOOK_ID = new Map<
  WebhookId,
  WebhookDelivery[]
>(
  WEBHOOK_SEEDS.map((seed, index) => [
    index + 1,
    createDeliveries(seed, index + 1),
  ]),
);

// PROTOTYPE: mocked
export const MOCK_WEBHOOKS: Webhook[] = WEBHOOK_SEEDS.map((seed, index) => {
  const id = index + 1;
  const lastDelivery = MOCK_DELIVERIES_BY_WEBHOOK_ID.get(id)?.[0];
  return {
    id,
    name: seed.name,
    url: seed.url,
    active: seed.active,
    creator: CREATORS[seed.creator],
    created_at: now.subtract(seed.createdDaysAgo, "day").toISOString(),
    last_delivery: lastDelivery
      ? {
          at: lastDelivery.at,
          status: lastDelivery.status,
          error: lastDelivery.error,
        }
      : null,
  };
});
