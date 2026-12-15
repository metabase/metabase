// eslint-disable-next-line metabase/no-external-references-for-sdk-package-code -- the Node config bundle of the dev server runs this, not the package's browser bundle
import { isObject } from "metabase-types/guards";

import {
  DATA_APP_MB_API_KEY_ENV,
  DATA_APP_MB_URL_ENV,
  parseInstanceUrl,
} from "../constants/env";

const INSTANCE_QUERY_PATH = "/api/dataset/instance";

type InstanceQueryOptions = {
  instanceUrl: string | null;
  apiKey: string | undefined;
  query: unknown;
};

const isRedirect = (status: number) => status >= 300 && status < 400;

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
      // A followed redirect would send the API key to wherever it points.
      redirect: "manual",
    },
  );

  if (isRedirect(response.status)) {
    throw new Error(
      `${instanceUrl} answered with a redirect to ${response.headers.get("location") ?? "another address"}, which the dev server does not follow. Set ${DATA_APP_MB_URL_ENV} to the URL that the instance answers on.`,
    );
  }

  if (response.status === 401 || response.status === 403) {
    throw new Error(
      `The instance refused to read the query (${response.status}). Set ${DATA_APP_MB_API_KEY_ENV} to an API key in the Administrators group.`,
    );
  }

  if (!response.ok) {
    throw new Error(
      `The instance could not read the query: ${await response.text()}`,
    );
  }

  const body: unknown = await response.json();

  if (!isObject(body) || !isObject(body.query)) {
    throw new Error("The instance returned no query.");
  }

  return body.query;
}
