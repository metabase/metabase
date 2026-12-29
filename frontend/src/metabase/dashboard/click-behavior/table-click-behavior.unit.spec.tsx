import userEvent from "@testing-library/user-event";

import { createMockState } from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import {
  createEvent,
  fireEvent,
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
} from "__support__/ui";
import { dashboardClickActionMode } from "metabase/dashboard/click-behavior/mode";
import { mockIsEmbeddingSdk } from "metabase/embedding-sdk/mocks/config-mock";
import type { Path } from "metabase/router";
import Visualization from "metabase/visualizations/components/Visualization";
import { registerVisualizations } from "metabase/visualizations/register";
import { loadVisualizationComponents } from "metabase/viz-core";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import { getColumnKey } from "metabase-lib/v1/queries/utils/column-key";
import type { Card, ClickBehavior } from "metabase-types/api";
import {
  createMockCard,
  createMockColumn,
  createMockDashboard,
  createMockDatasetData,
  createMockSingleSeries,
} from "metabase-types/api/mocks";
import { createSampleDatabase } from "metabase-types/api/mocks/presets";

registerVisualizations();

const COLUMN = createMockColumn({
  name: "count",
  display_name: "count",
  source: "native",
  base_type: "type/Integer",
  effective_type: "type/Integer",
  field_ref: ["field", "count", { "base-type": "type/Integer" }],
});
const TARGET_CARD = createNativeCard({ id: 10, name: "Orders" });
const TARGET_DASHBOARD = createMockDashboard({ id: 20, parameters: [] });

const URL_BEHAVIOR: ClickBehavior = {
  type: "link",
  linkType: "url",
  linkTemplate: "https://example.com/{{count}}",
};
const QUESTION_BEHAVIOR: ClickBehavior = {
  type: "link",
  linkType: "question",
  targetId: TARGET_CARD.id,
  parameterMapping: {},
};
const DASHBOARD_BEHAVIOR: ClickBehavior = {
  type: "link",
  linkType: "dashboard",
  targetId: TARGET_DASHBOARD.id,
  parameterMapping: {},
};

function createNativeCard(opts: Partial<Card>) {
  return createMockCard({
    ...opts,
    query_type: "native",
    dataset_query: Lib.toJsQuery(
      Lib.createTestNativeQuery(SAMPLE_PROVIDER, {
        query: "SELECT 1112 AS count",
      }),
    ),
  });
}

type SetupOpts = {
  clickBehavior?: ClickBehavior;
};

function setup({ clickBehavior }: SetupOpts) {
  const onSameOriginNavigation = jest.fn<void, [Partial<Path>]>();
  const card = createNativeCard({
    id: 1,
    display: "table",
    result_metadata: [COLUMN],
    visualization_settings: {
      column_settings: {
        [getColumnKey(COLUMN)]: { click_behavior: clickBehavior },
      },
    },
  });

  renderWithProviders(
    <Visualization
      rawSeries={[
        createMockSingleSeries(card, {
          data: createMockDatasetData({ cols: [COLUMN], rows: [[1112]] }),
        }),
      ]}
      width={600}
      height={400}
      isDashboard
      mode={dashboardClickActionMode}
      getExtraDataForClick={() => ({
        questions: { [TARGET_CARD.id]: TARGET_CARD },
        dashboards: { [TARGET_DASHBOARD.id]: TARGET_DASHBOARD },
        parameters: [],
      })}
      onSameOriginNavigation={onSameOriginNavigation}
    />,
    {
      storeInitialState: createMockState({
        entities: createMockEntitiesState({
          databases: [createSampleDatabase()],
          questions: [card, TARGET_CARD],
        }),
      }),
    },
  );

  return { onSameOriginNavigation };
}

const isSelected = () =>
  screen
    .getAllByRole("gridcell")
    .some((cell) => cell.getAttribute("aria-selected") === "true");

// jsdom does not navigate, so whether the click was left to the browser is
// observable only through `defaultPrevented`.
function clickWith(element: HTMLElement, modifiers: MouseEventInit) {
  fireEvent.mouseDown(element, modifiers);
  fireEvent.mouseUp(element, modifiers);
  const click = createEvent.click(element, modifiers);
  fireEvent(element, click);
  return { isLeftToBrowser: !click.defaultPrevented };
}

describe("table column click behavior (metabase#72467)", () => {
  beforeAll(async () => {
    mockGetBoundingClientRect();
    await loadVisualizationComponents(["table"]);
  });

  it.each([
    {
      name: "URL",
      clickBehavior: URL_BEHAVIOR,
      href: /^https:\/\/example\.com\/1112$/,
    },
    {
      name: "question",
      clickBehavior: QUESTION_BEHAVIOR,
      href: /\/question\/10-orders/,
    },
    {
      name: "dashboard",
      clickBehavior: DASHBOARD_BEHAVIOR,
      href: /\/dashboard\/20/,
    },
  ])(
    "renders a native link to a $name destination",
    async ({ clickBehavior, href }) => {
      setup({ clickBehavior });

      const link = await screen.findByRole("link", { name: "1,112" });
      await userEvent.hover(link);

      expect(link).toHaveAttribute("href", expect.stringMatching(href));
    },
  );

  it.each([{ metaKey: true }, { ctrlKey: true }])(
    "leaves a click with %j to the browser, without navigating or selecting the cell",
    async (modifiers) => {
      const { onSameOriginNavigation } = setup({
        clickBehavior: QUESTION_BEHAVIOR,
      });
      const link = await screen.findByRole("link", { name: "1,112" });
      await userEvent.hover(link);

      expect(clickWith(link, modifiers).isLeftToBrowser).toBe(true);
      expect(onSameOriginNavigation).not.toHaveBeenCalled();
      expect(isSelected()).toBe(false);
    },
  );

  it("navigates in-app once on a plain click", async () => {
    const { onSameOriginNavigation } = setup({
      clickBehavior: QUESTION_BEHAVIOR,
    });
    const link = await screen.findByRole("link", { name: "1,112" });
    await userEvent.hover(link);

    expect(clickWith(link, {}).isLeftToBrowser).toBe(false);
    expect(onSameOriginNavigation).toHaveBeenCalledTimes(1);
    expect(onSameOriginNavigation).toHaveBeenCalledWith(
      expect.objectContaining({ pathname: "/question/10-orders" }),
    );
  });

  it("does not link to an unsafe URL", async () => {
    setup({
      clickBehavior: {
        type: "link",
        linkType: "url",
        linkTemplate: "javascript:alert({{count}})",
      },
    });
    await userEvent.hover(await screen.findByText("1,112"));

    expect(screen.queryByRole("link")).not.toBeInTheDocument();
  });

  it("still selects a cell on cmd+click when its link target is unavailable", async () => {
    setup({ clickBehavior: { ...QUESTION_BEHAVIOR, targetId: 999 } });
    const cell = await screen.findByText("1,112");

    clickWith(cell, { metaKey: true });

    expect(isSelected()).toBe(true);
  });

  it("does not render a native link in the embedding SDK", async () => {
    await mockIsEmbeddingSdk();
    setup({ clickBehavior: URL_BEHAVIOR });

    expect(await screen.findByText("1,112")).toBeInTheDocument();
    expect(screen.queryByRole("link")).not.toBeInTheDocument();
  });

  it("still selects a cell without click behavior on cmd+click", async () => {
    setup({});
    const cell = await screen.findByText("1,112");

    clickWith(cell, { metaKey: true });

    expect(screen.queryByRole("link")).not.toBeInTheDocument();
    expect(isSelected()).toBe(true);
  });
});
