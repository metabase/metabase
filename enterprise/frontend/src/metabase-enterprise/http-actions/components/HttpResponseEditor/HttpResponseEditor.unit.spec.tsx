import { renderWithProviders, screen, within } from "__support__/ui";
import type {
  ActionTestResult,
  HttpActionDefinition,
} from "metabase-types/api";
import {
  MOCK_HTTP_SERVICE_ENTITY_ID,
  createMockActionTestResult,
  createMockHttpAction,
} from "metabase-types/api/mocks";

import { HttpResponseEditor } from "./HttpResponseEditor";

const LOOKUP_DEAL: HttpActionDefinition = {
  service: MOCK_HTTP_SERVICE_ENTITY_ID,
  request: { method: "GET", path: "/deals/{{params.deal_id}}" },
  response: { result: { id: "string" } },
};

type SetupOpts = {
  /** The action's own cache: a TTL, or `false` for none. */
  ownCache?: number | false;
  /** The TTL of the service's cache; none when undefined. */
  serviceTtlSeconds?: number;
  testRun?: ActionTestResult;
};

function setup({ ownCache, serviceTtlSeconds, testRun }: SetupOpts = {}) {
  const cache =
    typeof ownCache === "number" ? { ttl_seconds: ownCache } : ownCache;
  const definition: HttpActionDefinition = {
    ...LOOKUP_DEAL,
    response: {
      ...LOOKUP_DEAL.response,
      ...(cache !== undefined ? { cache } : {}),
    },
  };
  renderWithProviders(
    <HttpResponseEditor
      response={definition.response}
      inherited={
        serviceTtlSeconds !== undefined
          ? { cache: { ttl_seconds: serviceTtlSeconds } }
          : null
      }
      testRun={testRun}
      actionCache={{
        action: createMockHttpAction({ id: 1, http_action: definition }),
        mayWrite: false,
      }}
    />,
  );
}

function getCacheRegion() {
  return screen.getByRole("region", { name: "Cache" });
}

describe("HttpResponseEditor cache", () => {
  it("has no row for an action of a service that doesn't cache", () => {
    setup();

    expect(
      screen.queryByRole("region", { name: "Cache" }),
    ).not.toBeInTheDocument();
  });

  it("shows the service's time while the action sets none of its own", () => {
    setup({ serviceTtlSeconds: 300 });

    expect(within(getCacheRegion()).getByText("5m")).toBeInTheDocument();
    expect(
      within(getCacheRegion()).getByText("From the service"),
    ).toBeInTheDocument();
    expect(
      within(getCacheRegion()).getByRole("button", { name: "Clear cache" }),
    ).toBeEnabled();
  });

  it("shows the action's own lower time", () => {
    setup({ serviceTtlSeconds: 300, ownCache: 60 });

    expect(within(getCacheRegion()).getByText("1m")).toBeInTheDocument();
    expect(
      within(getCacheRegion()).queryByText("From the service"),
    ).not.toBeInTheDocument();
  });

  it("shows an action that doesn't cache, with nothing to clear", () => {
    setup({ serviceTtlSeconds: 300, ownCache: false });

    expect(
      within(getCacheRegion()).getByText("Doesn't cache"),
    ).toBeInTheDocument();
    expect(
      within(getCacheRegion()).queryByText("From the service"),
    ).not.toBeInTheDocument();
    expect(
      within(getCacheRegion()).queryByRole("button", { name: "Clear cache" }),
    ).not.toBeInTheDocument();
  });

  it("notes a Cache-Control of the last test response that the cache overrides", () => {
    setup({
      serviceTtlSeconds: 300,
      testRun: createMockActionTestResult({
        response: {
          status: 200,
          headers: { "Cache-Control": "no-store" },
          body: {},
          content_type: "application/json",
          truncated: false,
        },
      }),
    });

    expect(
      within(getCacheRegion()).getByText(
        "The last test response says Cache-Control: no-store. The setting here overrides it.",
      ),
    ).toBeInTheDocument();
  });
});
