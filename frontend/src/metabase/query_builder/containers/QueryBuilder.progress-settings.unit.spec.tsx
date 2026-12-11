import userEvent from "@testing-library/user-event";

import { screen, waitFor, within } from "__support__/ui";
import { registerVisualizations } from "metabase/visualizations/register";
import { loadVisualizationComponents } from "metabase/viz-core";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type { Card, Dataset } from "metabase-types/api";
import {
  createMockCard,
  createMockColumn,
  createMockDataset,
  createMockDatasetData,
} from "metabase-types/api/mocks";
import { ORDERS_ID } from "metabase-types/api/mocks/presets";

import { setup } from "./test-utils";

registerVisualizations();

beforeAll(() => loadVisualizationComponents(["progress"]));

const COUNT_COLUMN = createMockColumn({
  name: "count",
  display_name: "Count",
  base_type: "type/BigInteger",
  source: "aggregation",
});

const SUM_COLUMN = createMockColumn({
  name: "sum",
  display_name: "Sum of Total",
  base_type: "type/Float",
  source: "aggregation",
});

const AVG_COLUMN = createMockColumn({
  name: "avg",
  display_name: "Average of Quantity",
  base_type: "type/Float",
  source: "aggregation",
});

function createOrdersCard(aggregationCount: number): Card {
  const aggregations = [
    { type: "operator" as const, operator: "count" as const, args: [] },
    {
      type: "operator" as const,
      operator: "sum" as const,
      args: [{ type: "column" as const, name: "TOTAL" }],
    },
    {
      type: "operator" as const,
      operator: "avg" as const,
      args: [{ type: "column" as const, name: "QUANTITY" }],
    },
  ].slice(0, aggregationCount);

  return createMockCard({
    id: 1,
    name: "Progress question",
    display: "progress",
    visualization_settings: {},
    dataset_query: Lib.toJsQuery(
      Lib.createTestQuery(SAMPLE_PROVIDER, {
        stages: [{ source: { type: "table", id: ORDERS_ID }, aggregations }],
      }),
    ),
  });
}

function createDataset(
  cols: Dataset["data"]["cols"],
  row: (number | null)[],
): Dataset {
  return createMockDataset({
    data: createMockDatasetData({ cols, rows: [row] }),
  });
}

async function openDisplaySettings() {
  await userEvent.click(screen.getByTestId("viz-settings-button"));
  const sidebar = await screen.findByTestId("chartsettings-sidebar");
  await userEvent.click(within(sidebar).getByText("Display"));
  return sidebar;
}

async function openGoalSourceMenu() {
  const sidebar = screen.getByTestId("chartsettings-sidebar");
  await userEvent.hover(
    within(sidebar).getByPlaceholderText("Enter goal value"),
  );
  await userEvent.click(
    within(sidebar).getByRole("button", { name: "Pick a dynamic value" }),
  );
  return screen.findByRole("menu");
}

function getQueryBuilderMain() {
  return screen.getByTestId("query-builder-main");
}

describe("QueryBuilder > progress chart settings", () => {
  it("should exclude the value column from the goal column options", async () => {
    const card = createOrdersCard(3);
    await setup({
      card,
      dataset: createDataset(
        [COUNT_COLUMN, SUM_COLUMN, AVG_COLUMN],
        [18760, 1510621.68, 3.71],
      ),
    });

    const sidebar = await openDisplaySettings();

    // set the value field to Sum of Total
    await userEvent.click(within(sidebar).getByDisplayValue("Count"));
    await userEvent.click(
      await screen.findByRole("option", { name: "Sum of Total" }),
    );
    expect(
      await within(sidebar).findByDisplayValue("Sum of Total"),
    ).toBeInTheDocument();

    const rootMenu = await openGoalSourceMenu();
    await userEvent.click(
      within(rootMenu).getByRole("menuitem", {
        name: /Value from this question/,
      }),
    );

    // Count and Average of Quantity are offered, the value column is not
    const countItem = await screen.findByRole("menuitem", { name: /Count/ });
    expect(
      screen.getByRole("menuitem", { name: /Average of Quantity/ }),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("menuitem", { name: /Sum of Total/ }),
    ).not.toBeInTheDocument();

    await userEvent.click(countItem);

    expect(
      await within(sidebar).findByRole("button", {
        name: "Change value source",
      }),
    ).toBeInTheDocument();
    expect(
      await within(getQueryBuilderMain()).findByText("Goal 18,760"),
    ).toBeInTheDocument();
  });

  it("should be backwards compatible and not show the value field selector with a single numeric column", async () => {
    const card = {
      ...createOrdersCard(1),
      visualization_settings: { "progress.goal": 1000 },
    };
    await setup({
      card,
      dataset: createDataset([COUNT_COLUMN], [18760]),
    });

    const main = getQueryBuilderMain();
    expect(await within(main).findByText("18,760")).toBeInTheDocument();
    expect(within(main).getByText("Goal 1,000")).toBeInTheDocument();

    const sidebar = await openDisplaySettings();
    expect(within(sidebar).getByText("Goal")).toBeInTheDocument();
    expect(within(sidebar).getByText("Color")).toBeInTheDocument();
    expect(within(sidebar).queryByText("Value")).not.toBeInTheDocument();

    const rootMenu = await openGoalSourceMenu();
    expect(
      within(rootMenu).queryByRole("menuitem", {
        name: /Value from this question/,
      }),
    ).not.toBeInTheDocument();
    expect(
      within(rootMenu).getByRole("menuitem", {
        name: /Value from another question/,
      }),
    ).toBeInTheDocument();
  });

  it("should allow value field selection with multiple numeric columns and switching the goal between a custom value and a column reference (metabase#85219)", async () => {
    const card = createOrdersCard(2);
    await setup({
      card,
      dataset: createDataset([COUNT_COLUMN, SUM_COLUMN], [18760, 1510621.68]),
    });

    const sidebar = await openDisplaySettings();
    expect(within(sidebar).getByText("Value")).toBeInTheDocument();
    // the first numeric column is the default value
    expect(within(sidebar).getByDisplayValue("Count")).toBeInTheDocument();

    const rootMenu = await openGoalSourceMenu();
    // the only other numeric column is picked directly
    await userEvent.click(
      within(rootMenu).getByRole("menuitem", {
        name: /Value from this question/,
      }),
    );

    expect(
      await within(sidebar).findByRole("button", {
        name: "Change value source",
      }),
    ).toBeInTheDocument();
    expect(
      await within(getQueryBuilderMain()).findByText("Goal 1,510,621.68"),
    ).toBeInTheDocument();

    // removing the column reference goes back to a custom value
    await userEvent.click(
      within(sidebar).getByRole("button", { name: "Remove value source" }),
    );
    expect(
      await within(sidebar).findByPlaceholderText("Enter goal value"),
    ).toBeInTheDocument();
    expect(
      await within(getQueryBuilderMain()).findByText("Goal 0"),
    ).toBeInTheDocument();

    // change the value to Sum of Total
    await userEvent.click(within(sidebar).getByDisplayValue("Count"));
    await userEvent.click(
      await screen.findByRole("option", { name: "Sum of Total" }),
    );
    expect(
      await within(sidebar).findByDisplayValue("Sum of Total"),
    ).toBeInTheDocument();
    await waitFor(() =>
      expect(
        within(getQueryBuilderMain()).getByText("1,510,621.68"),
      ).toBeInTheDocument(),
    );
  });

  it("should handle a native query with both value and goal columns", async () => {
    const card = createMockCard({
      id: 1,
      name: "Native progress",
      display: "progress",
      visualization_settings: {},
      dataset_query: Lib.toJsQuery(
        Lib.createTestNativeQuery(SAMPLE_PROVIDER, {
          query: 'select 75000 as "value", 100000 as "goal";',
        }),
      ),
    });
    await setup({
      card,
      dataset: createDataset(
        [
          createMockColumn({
            name: "value",
            display_name: "value",
            base_type: "type/Integer",
            source: "native",
          }),
          createMockColumn({
            name: "goal",
            display_name: "goal",
            base_type: "type/Integer",
            source: "native",
          }),
        ],
        [75000, 100000],
      ),
    });

    await openDisplaySettings();
    const rootMenu = await openGoalSourceMenu();
    await userEvent.click(
      within(rootMenu).getByRole("menuitem", {
        name: /Value from this question/,
      }),
    );

    const main = getQueryBuilderMain();
    expect(await within(main).findByText("Goal 100,000")).toBeInTheDocument();
    expect(within(main).getByText("75,000")).toBeInTheDocument();
  });
});
