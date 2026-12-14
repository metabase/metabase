import type { WebhookId } from "./types";

const ROOT_URL = "/monitor/webhooks";

export function monitorWebhooks() {
  return ROOT_URL;
}

export function monitorWebhookDetail(id: WebhookId) {
  return `${ROOT_URL}/${id}`;
}
