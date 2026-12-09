import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupUpdateSettingEndpoint } from "__support__/server-mocks";
import { screen, waitFor } from "__support__/ui";
import { reinitialize } from "metabase/plugins";
import { createMockCollection } from "metabase-types/api/mocks";

import { createMockMetricResult } from "../test-utils";
import type { MetricResult } from "../types";

import { type SetupOpts, setup as baseSetup } from "./setup";

const CURATED_ONLY_SWITCH_NAME = "Only show verified or curated metrics";
const ALL_SWITCH_NAME = "Show all metrics";

function createMetrics({ verified }: { verified: boolean }): MetricResult[] {
  const collection = createMockCollection({
    id: "root",
    name: "Our analytics",
  });
  return [
    createMockMetricResult({ id: 1, name: "Orders model metric", collection }),
    createMockMetricResult({
      id: 2,
      name: "Count of orders",
      collection,
      moderated_status: verified ? "verified" : null,
    }),
  ];
}

const PLUGIN_SETUPS: SetupOpts[] = [
  {
    tokenFeatures: { content_verification: true },
    enterprisePlugins: ["content_verification"],
  },
  {
    tokenFeatures: { remote_sync: true },
    enterprisePlugins: ["remote_sync"],
  },
];

function getSettingBodies() {
  return fetchMock.callHistory
    .calls("path:/api/setting/browse-filter-only-verified-metrics", {
      method: "PUT",
    })
    .map((call): unknown => JSON.parse(String(call.options.body)));
}

function getLastMetricsRequestParams() {
  const lastCall = fetchMock.callHistory
    .calls("path:/api/search")
    .map((call) => new URL(call.url).searchParams)
    .filter((params) => params.get("limit") !== "0")
    .at(-1);
  return lastCall;
}

describe.each(PLUGIN_SETUPS)(
  "BrowseMetrics (EE with $enterprisePlugins.0 plugin)",
  (pluginSetup) => {
    afterEach(reinitialize);

    function setupCuratedFilter(opts: SetupOpts) {
      setupUpdateSettingEndpoint();
      baseSetup({ ...pluginSetup, ...opts });
    }

    it("does not show curated metrics filter when no metric is curated", async () => {
      setupCuratedFilter({
        metrics: createMetrics({ verified: false }),
        verifiedMetricsFilter: true,
      });

      expect(
        await screen.findByText("Orders model metric"),
      ).toBeInTheDocument();
      expect(screen.getByText("Count of orders")).toBeInTheDocument();
      expect(screen.queryByRole("switch")).not.toBeInTheDocument();
      expect(getLastMetricsRequestParams()?.has("curated")).toBe(false);
    });

    it("shows only curated metrics when filter setting is on, and every metric after turning it off", async () => {
      setupCuratedFilter({
        metrics: createMetrics({ verified: true }),
        verifiedMetricsFilter: true,
      });

      const curatedSwitch = await screen.findByRole("switch", {
        name: ALL_SWITCH_NAME,
      });
      expect(curatedSwitch).toHaveAttribute("aria-selected", "true");
      expect(await screen.findByText("Count of orders")).toBeInTheDocument();
      expect(screen.queryByText("Orders model metric")).not.toBeInTheDocument();
      expect(getLastMetricsRequestParams()?.get("curated")).toBe("true");

      await userEvent.click(curatedSwitch);

      await waitFor(() =>
        expect(getSettingBodies()).toEqual([{ value: false }]),
      );
      expect(
        await screen.findByText("Orders model metric"),
      ).toBeInTheDocument();
      expect(screen.getByText("Count of orders")).toBeInTheDocument();
      expect(
        screen.getByRole("switch", { name: CURATED_ONLY_SWITCH_NAME }),
      ).toHaveAttribute("aria-selected", "false");
    });

    it("shows every metric when filter setting is off, and only curated metrics after turning it on", async () => {
      setupCuratedFilter({
        metrics: createMetrics({ verified: true }),
        verifiedMetricsFilter: false,
      });

      const curatedSwitch = await screen.findByRole("switch", {
        name: CURATED_ONLY_SWITCH_NAME,
      });
      expect(curatedSwitch).toHaveAttribute("aria-selected", "false");
      expect(
        await screen.findByText("Orders model metric"),
      ).toBeInTheDocument();
      expect(screen.getByText("Count of orders")).toBeInTheDocument();

      await userEvent.click(curatedSwitch);

      await waitFor(() =>
        expect(getSettingBodies()).toEqual([{ value: true }]),
      );
      await waitFor(() =>
        expect(
          screen.queryByText("Orders model metric"),
        ).not.toBeInTheDocument(),
      );
      expect(screen.getByText("Count of orders")).toBeInTheDocument();
      expect(
        screen.getByRole("switch", { name: ALL_SWITCH_NAME }),
      ).toHaveAttribute("aria-selected", "true");
      expect(getLastMetricsRequestParams()?.get("curated")).toBe("true");
    });
  },
);
