import type { StoryObj } from "@storybook/react";
import { HttpResponse, http } from "msw";

import * as Urls from "metabase/urls";
import {
  createMockCollection,
  createMockDataTestRun,
  createMockDatabase,
  createMockMeasureTest,
  createMockSegmentTest,
  createMockTable,
} from "metabase-types/api/mocks";

import type { TableItemTestUrls } from "../../hooks/use-table-item-test-urls";
import type { TableItemUrlOpts } from "../../table-items";
import { DataTestStoryDecorator } from "../../tests/story-decorator";

import { TableItemTestHeader } from "./TableItemTestHeader";

const DATABASE = createMockDatabase({ id: 1, name: "Warehouse" });
const TABLE = createMockTable({
  id: 42,
  db_id: DATABASE.id,
  db: DATABASE,
  schema: "PUBLIC",
  display_name: "Orders",
});
const SEGMENT = { id: 7, name: "Paid orders" };
const MEASURE = { id: 8, name: "Total revenue" };
const SEGMENT_TEST = createMockSegmentTest({
  id: 2,
  segment_id: SEGMENT.id,
  name: "Refunds are excluded",
});
const MEASURE_TEST = createMockMeasureTest({
  id: 3,
  measure_id: MEASURE.id,
  name: "Refunds are not counted",
});
const DATA_MODEL_TABLE_PARAMS = {
  databaseId: DATABASE.id,
  schemaName: "PUBLIC",
  tableId: TABLE.id,
};

function getUrls(
  location: TableItemTestUrls["location"],
  itemListUrl: string,
  getItemUrl: (item: TableItemUrlOpts) => string,
): TableItemTestUrls {
  return {
    location,
    itemListUrl,
    getItemUrl,
    getTestListUrl: (item) => Urls.dataTestList(getItemUrl(item)),
    getTestUrl: (item, testId) => Urls.dataTest(getItemUrl(item), testId),
    getTestRunsUrl: (item, testId) =>
      Urls.dataTestRuns(Urls.dataTest(getItemUrl(item), testId)),
  };
}

const PUBLISHED_SEGMENT_URLS = getUrls(
  "published-table",
  Urls.dataStudioTableSegments(TABLE.id),
  (segment) => Urls.dataStudioPublishedTableSegment(TABLE.id, segment),
);
const PUBLISHED_MEASURE_URLS = getUrls(
  "published-table",
  Urls.dataStudioTableMeasures(TABLE.id),
  (measure) => Urls.dataStudioPublishedTableMeasure(TABLE.id, measure),
);
const DATA_MODEL_MEASURE_URLS = getUrls(
  "data-model",
  Urls.dataStudioData({ ...DATA_MODEL_TABLE_PARAMS, tab: "measures" }),
  ({ id }) =>
    Urls.dataStudioDataModelMeasure({
      ...DATA_MODEL_TABLE_PARAMS,
      measureId: id,
    }),
);

type Story = StoryObj<typeof TableItemTestHeader>;

export default {
  title: "App/Data Studio/Data testing/TableItemTestHeader",
  component: TableItemTestHeader,
  decorators: [DataTestStoryDecorator],
  parameters: {
    msw: {
      handlers: [
        http.get("/api/collection/root", () =>
          HttpResponse.json(createMockCollection({ id: "root" })),
        ),
      ],
    },
  },
  args: {
    kind: "measure",
    item: MEASURE,
    table: TABLE,
    test: MEASURE_TEST,
    urls: PUBLISHED_MEASURE_URLS,
    selectedTab: "overview",
  },
};

export const MeasureTestOverview: Story = {
  name: "Measure test overview",
};

export const MeasureTestRuns: Story = {
  name: "Measure test runs",
  args: { selectedTab: "runs" },
};

export const MeasureTestRun: Story = {
  name: "Measure test run",
  args: {
    selectedTab: "runs",
    run: createMockDataTestRun({
      test_type: "measure",
      test_id: MEASURE_TEST.id,
    }),
  },
};

export const DataModelMeasureTest: Story = {
  name: "Data model measure test",
  args: { urls: DATA_MODEL_MEASURE_URLS },
};

export const SegmentTestOverview: Story = {
  name: "Segment test overview",
  args: {
    kind: "segment",
    item: SEGMENT,
    test: SEGMENT_TEST,
    urls: PUBLISHED_SEGMENT_URLS,
  },
};
