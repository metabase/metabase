import { mockGetBoundingClientRect } from "__support__/ui";
import {
  type ContentTranslationTestSetupOptions,
  setupForContentTranslationTest,
} from "metabase/content-translation/test-utils";
import type { RawSeries } from "metabase-types/api";
import {
  createMockCard,
  createMockColumn,
  createMockDatasetData,
} from "metabase-types/api/mocks";

import { PreviewGrid } from "../PreviewGrid";

const SERIES: RawSeries = [
  {
    card: createMockCard({ display: "table" }),
    data: createMockDatasetData({
      cols: [
        createMockColumn({
          name: "CATEGORY",
          display_name: "Category",
          base_type: "type/Text",
          effective_type: "type/Text",
          field_ref: ["field", 1, null],
        }),
        createMockColumn({
          name: "PRICE",
          display_name: "Products → Price",
          base_type: "type/Float",
          effective_type: "type/Float",
          field_ref: ["field", 2, { "join-alias": "Products" }],
        }),
        createMockColumn({
          name: "Label",
          display_name: "Label",
          base_type: "type/Text",
          effective_type: "type/Text",
          field_ref: ["expression", "Label"],
        }),
      ],
      rows: [["Gizmo", 25.1, "Gizmo label"]],
    }),
  },
];

export const setup = (options: ContentTranslationTestSetupOptions = {}) => {
  mockGetBoundingClientRect({ height: 1000 });
  return setupForContentTranslationTest({
    ...options,
    component: <PreviewGrid series={SERIES} calculatedStart={2} />,
  });
};
