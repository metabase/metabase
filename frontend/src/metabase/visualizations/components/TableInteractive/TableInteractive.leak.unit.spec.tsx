import { requireGarbageCollection, settleAndCollect } from "__support__/memory";
import {
  act,
  createMockDOMRect,
  renderWithProviders,
  screen,
} from "__support__/ui";
import Visualization from "metabase/visualizations/components/Visualization";
import { registerVisualizations } from "metabase/visualizations/register";
import { loadVisualizationComponents } from "metabase/viz-core";
import type { DatasetData } from "metabase-types/api";
import {
  createMockCard,
  createMockCategoryColumn,
  createMockDataset,
  createMockNumericColumn,
} from "metabase-types/api/mocks";

registerVisualizations();

beforeAll(() => loadVisualizationComponents(["table"]));

const REFRESHES = 8;
const RECENTLY_RENDERED_REFRESHES = 2;
const ROWS_PER_REFRESH = 40;

function createRefreshData(refresh: number): DatasetData {
  return createMockDataset({
    data: {
      cols: [
        createMockNumericColumn({ name: "ID", display_name: "ID" }),
        createMockCategoryColumn({ name: "TITLE", display_name: "Title" }),
      ],
      rows: Array.from({ length: ROWS_PER_REFRESH }, (_, index) => [
        index,
        `Refresh ${refresh} row ${index}`,
      ]),
    },
  }).data;
}

function mockLayout() {
  jest
    .spyOn(HTMLElement.prototype, "offsetWidth", "get")
    .mockImplementation(function (this: HTMLElement) {
      return (this.textContent ?? "").length * 8 + 16;
    });
  jest
    .spyOn(Element.prototype, "getBoundingClientRect")
    .mockImplementation(() => createMockDOMRect({ width: 800, height: 400 }));
}

function DashboardTable({ data }: { data: DatasetData }) {
  const series = [
    {
      card: createMockCard({ display: "table" }),
      ...createMockDataset({ data }),
    },
  ];
  return (
    <Visualization rawSeries={series} width={800} height={400} isDashboard />
  );
}

async function flushEffects() {
  await act(() => new Promise((resolve) => setTimeout(resolve, 0)));
}

describe("TableInteractive on an auto-refreshing dashboard", () => {
  beforeEach(() => {
    mockLayout();
  });

  afterEach(() => {
    jest.restoreAllMocks();
  });

  it("releases the columns of earlier refreshes", async () => {
    requireGarbageCollection();

    const { rerender } = renderWithProviders(
      <DashboardTable data={createRefreshData(0)} />,
    );
    await flushEffects();

    const earlierColumns = new Map<number, WeakRef<object>>();
    for (let refresh = 1; refresh <= REFRESHES; refresh++) {
      const data = createRefreshData(refresh);
      if (refresh <= REFRESHES - RECENTLY_RENDERED_REFRESHES) {
        earlierColumns.set(refresh, new WeakRef(data.cols[0]));
      }
      rerender(<DashboardTable data={data} />);
      await flushEffects();
    }

    expect(screen.getByText(`Refresh ${REFRESHES} row 0`)).toBeInTheDocument();

    await settleAndCollect();

    const retainedRefreshes = [...earlierColumns]
      .filter(([, column]) => column.deref() !== undefined)
      .map(([refresh]) => refresh);
    expect(retainedRefreshes).toEqual([]);
  });
});
