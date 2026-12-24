import type { StoryObj } from "@storybook/react";

import {
  createMockDataTestEmptyExpectation,
  createMockDataTestEqualsExpectation,
  createMockDataTestRowsData,
  createMockMeasureTest,
} from "metabase-types/api/mocks";

import { DataTestStoryDecorator } from "../../../tests/story-decorator";

import { MeasureTestDefinition } from "./MeasureTestDefinition";

const ORDERS_INPUT = {
  table: { schema: "public", name: "orders" },
  ...createMockDataTestRowsData({
    columns: [
      { name: "status", cast_type: "text" },
      { name: "total", cast_type: "numeric" },
    ],
    rows: [
      { status: "paid", total: 10 },
      { status: "refunded", total: 100 },
    ],
  }),
};
const TOTAL_IS_10 = createMockDataTestEqualsExpectation({
  name: "the total is 10",
  columns: [{ name: "result", cast_type: "numeric" }],
  rows: [{ result: 10 }],
});
const TOTAL_IS_NOT_NEGATIVE = createMockDataTestEmptyExpectation({
  name: "the total is not negative",
  sql: "SELECT * FROM {{output}} WHERE result < 0",
});

type Story = StoryObj<typeof MeasureTestDefinition>;

export default {
  title: "App/Data Studio/Data testing/MeasureTestDefinition",
  component: MeasureTestDefinition,
  decorators: [DataTestStoryDecorator],
};

export const Default: Story = {
  args: {
    test: createMockMeasureTest({
      inputs: [ORDERS_INPUT],
      expectations: [TOTAL_IS_10, TOTAL_IS_NOT_NEGATIVE],
    }),
  },
};

export const RowsCheckOnly: Story = {
  name: "Rows check only",
  args: {
    test: createMockMeasureTest({
      inputs: [ORDERS_INPUT],
      expectations: [TOTAL_IS_10],
    }),
  },
};

export const NoInputs: Story = {
  name: "No inputs",
  args: {
    test: createMockMeasureTest({
      inputs: [],
      expectations: [TOTAL_IS_10, TOTAL_IS_NOT_NEGATIVE],
    }),
  },
};
