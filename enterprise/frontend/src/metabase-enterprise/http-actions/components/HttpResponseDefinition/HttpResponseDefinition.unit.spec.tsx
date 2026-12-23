import { renderWithProviders, screen, within } from "__support__/ui";
import type {
  ActionTestResult,
  HttpActionOwnResponse,
} from "metabase-types/api";
import {
  createMockActionTestResult,
  createMockHttpAction,
} from "metabase-types/api/mocks";

import { HttpResponseDefinition } from "./HttpResponseDefinition";

type SetupOpts = {
  cache?: HttpActionOwnResponse["cache"];
  /** The TTL of the service's cache; none when undefined. */
  serviceTtlSeconds?: number;
  testRun?: ActionTestResult;
};

function setup({ cache, serviceTtlSeconds, testRun }: SetupOpts = {}) {
  renderWithProviders(
    <HttpResponseDefinition
      response={{ cache }}
      inherited={
        serviceTtlSeconds !== undefined
          ? { cache: { ttl_seconds: serviceTtlSeconds } }
          : null
      }
      testRun={testRun}
      actionCache={{ action: createMockHttpAction(), mayWrite: false }}
    />,
  );
}

function getCacheRegion() {
  return screen.getByRole("region", { name: "Cache" });
}

describe("HttpResponseDefinition cache", () => {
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
    setup({ serviceTtlSeconds: 300, cache: { ttl_seconds: 60 } });

    expect(within(getCacheRegion()).getByText("1m")).toBeInTheDocument();
    expect(
      within(getCacheRegion()).queryByText("From the service"),
    ).not.toBeInTheDocument();
  });

  it("shows an action that doesn't cache, with nothing to clear", () => {
    setup({ serviceTtlSeconds: 300, cache: false });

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
