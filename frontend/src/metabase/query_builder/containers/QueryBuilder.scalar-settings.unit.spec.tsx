import userEvent from "@testing-library/user-event";

import { screen, waitFor, within } from "__support__/ui";
import { registerVisualizations } from "metabase/visualizations/register";
import { loadVisualizationComponents } from "metabase/viz-core";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import {
  createMockCard,
  createMockColumn,
  createMockDataset,
  createMockDatasetData,
} from "metabase-types/api/mocks";
import { ORDERS_ID } from "metabase-types/api/mocks/presets";

import { setup } from "./test-utils";

registerVisualizations();

beforeAll(() => loadVisualizationComponents(["scalar"]));

const COUNT_CARD = createMockCard({
  id: 1,
  name: "Scalar question",
  display: "scalar",
  visualization_settings: {},
  dataset_query: Lib.toJsQuery(
    Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          aggregations: [{ type: "operator", operator: "count", args: [] }],
        },
      ],
    }),
  ),
});

const COUNT_DATASET = createMockDataset({
  data: createMockDatasetData({
    cols: [
      createMockColumn({
        name: "count",
        display_name: "Count",
        base_type: "type/BigInteger",
        source: "aggregation",
      }),
    ],
    rows: [[18760]],
  }),
});

const NATIVE_DATE_CARD = createMockCard({
  id: 2,
  name: "Native date",
  display: "scalar",
  visualization_settings: {},
  dataset_query: Lib.toJsQuery(
    Lib.createTestNativeQuery(SAMPLE_PROVIDER, {
      query: "SELECT cast('2024-05-01T00:00:00Z'::timestamp as date)",
    }),
  ),
});

function createNativeDateDataset(
  baseType: "type/Date" | "type/DateTime",
  value: string,
) {
  return createMockDataset({
    data: createMockDatasetData({
      cols: [
        createMockColumn({
          name: "CAST('2024-05-01T00:00:00Z' AS DATE)",
          display_name: "CAST('2024-05-01T00:00:00Z' AS DATE)",
          base_type: baseType,
          effective_type: baseType,
          source: "native",
        }),
      ],
      rows: [[value]],
    }),
  });
}

async function openSettingsSidebar() {
  await userEvent.click(screen.getByTestId("viz-settings-button"));
  return screen.findByTestId("chartsettings-sidebar");
}

function getValueColor() {
  return screen
    .getByTestId("scalar-value")
    .style.getPropertyValue("--scalar-value-color");
}

describe("QueryBuilder > scalar chart settings", () => {
  it("should allow open-ended conditional color ranges", async () => {
    await setup({ card: COUNT_CARD, dataset: COUNT_DATASET });
    expect(await screen.findByTestId("scalar-value")).toHaveTextContent(
      "18,760",
    );

    const sidebar = await openSettingsSidebar();
    await userEvent.click(within(sidebar).getByText("Conditional colors"));

    // a range with no minimum
    await userEvent.click(
      within(sidebar).getByRole("button", { name: /add a range/i }),
    );
    const firstMin = within(sidebar).getByRole("textbox", {
      name: "Range 1 minimum",
    });
    await userEvent.clear(firstMin);
    await userEvent.tab();
    const firstMax = within(sidebar).getByRole("textbox", {
      name: "Range 1 maximum",
    });
    await userEvent.clear(firstMax);
    await userEvent.type(firstMax, "1000");
    await userEvent.tab();

    // a range with no maximum, which the value falls into
    await userEvent.click(
      within(sidebar).getByRole("button", { name: /add a range/i }),
    );
    const secondMin = await within(sidebar).findByRole("textbox", {
      name: "Range 2 minimum",
    });
    await userEvent.clear(secondMin);
    await userEvent.type(secondMin, "1000");
    await userEvent.tab();
    const secondMax = within(sidebar).getByRole("textbox", {
      name: "Range 2 maximum",
    });
    await userEvent.clear(secondMax);
    await userEvent.tab();

    const [, secondColorButton] = within(sidebar).getAllByTestId(
      "color-selector-button",
    );
    await userEvent.click(within(secondColorButton).getByRole("button"));
    const colorButtons = within(
      await screen.findByTestId("color-selector-popover"),
    ).getAllByRole("button");
    const pickedColor = colorButtons[4].getAttribute("aria-label");
    expect(pickedColor).toBeTruthy();
    // the value is in the second range, which does not have the picked color yet
    expect(getValueColor()).toBeTruthy();
    expect(getValueColor()).not.toBe(pickedColor);
    await userEvent.click(colorButtons[4]);

    await waitFor(() => expect(getValueColor()).toBe(pickedColor));

    await userEvent.hover(screen.getByTestId("scalar-value"));
    const tooltip = await screen.findByRole("tooltip");
    expect(tooltip).toHaveTextContent("≤ 1,000");
    expect(tooltip).toHaveTextContent("≥ 1,000");
  });

  it("should render a date without time (metabase#7494)", async () => {
    await setup({
      card: NATIVE_DATE_CARD,
      dataset: createNativeDateDataset("type/Date", "2024-04-30"),
    });

    expect(
      await within(screen.getByTestId("query-builder-main")).findByText(
        "April 30, 2024",
      ),
    ).toBeInTheDocument();

    const sidebar = await openSettingsSidebar();
    expect(await within(sidebar).findByText("Date style")).toBeInTheDocument();
    expect(
      within(sidebar).queryByText("Show the time"),
    ).not.toBeInTheDocument();
    expect(within(sidebar).queryByText("Time style")).not.toBeInTheDocument();
  });

  it("should offer the time settings for a date with time", async () => {
    await setup({
      card: NATIVE_DATE_CARD,
      dataset: createNativeDateDataset("type/DateTime", "2024-04-30T10:00:00"),
    });

    expect(
      await within(screen.getByTestId("query-builder-main")).findByText(
        "April 30, 2024, 10:00 AM",
      ),
    ).toBeInTheDocument();

    const sidebar = await openSettingsSidebar();
    expect(await within(sidebar).findByText("Date style")).toBeInTheDocument();
    expect(within(sidebar).getByText("Show the time")).toBeInTheDocument();
    expect(within(sidebar).getByText("Time style")).toBeInTheDocument();
  });
});
