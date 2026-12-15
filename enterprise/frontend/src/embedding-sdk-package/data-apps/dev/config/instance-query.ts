import { DATA_APP_MB_URL_ENV, parseInstanceUrl } from "../constants/env";

const INSTANCE_QUERY_PATH = "/api/dataset/instance";

type InstanceQueryOptions = {
  instanceUrl: string | null;
  apiKey: string | undefined;
  query: unknown;
};

const isQuery = (value: unknown): value is Record<string, unknown> =>
  typeof value === "object" && value !== null;

export async function toInstanceQuery({
  instanceUrl,
  apiKey,
  query,
}: InstanceQueryOptions): Promise<Record<string, unknown>> {
  if (!instanceUrl || !parseInstanceUrl(instanceUrl)) {
    throw new Error(
      `Set ${DATA_APP_MB_URL_ENV} to the URL of an instance to run the questions and actions of the repository.`,
    );
  }

  const response = await fetch(
    instanceUrl.replace(/\/+$/, "") + INSTANCE_QUERY_PATH,
    {
      method: "POST",
      headers: {
        "content-type": "application/json",
        ...(apiKey ? { "x-api-key": apiKey } : {}),
      },
      body: JSON.stringify({ query }),
    },
  );

  if (!response.ok) {
    throw new Error(
      `The instance could not read the query: ${await response.text()}`,
    );
  }

  const body: unknown = await response.json();

  if (!isQuery(body) || !isQuery(body.query)) {
    throw new Error("The instance returned no query.");
  }

  return body.query;
}
