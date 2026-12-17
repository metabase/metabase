import type { Meta, StoryObj } from "@storybook/react";

import { TestDataCard } from "./TestDataCard";

const meta = {
  title: "Components/Data display/TestDataCard",
  component: TestDataCard,
  args: {
    name: "public.orders",
    icon: "table2",
    description: "2 rows",
    data: {
      format: "rows",
      columns: [
        { name: "id", cast_type: "integer" },
        { name: "paid", cast_type: "boolean" },
      ],
      rows: [
        { id: 1, paid: false },
        { id: 2, paid: null },
      ],
    },
  },
} satisfies Meta<typeof TestDataCard>;

export default meta;

type Story = StoryObj<typeof meta>;

export const Rows: Story = {};
export const TypedPreview: Story = {
  args: {
    showColumnTypes: true,
    collapsible: true,
    preview: {
      maxRows: 1,
      maxColumns: 2,
      truncatedLabel: "Showing the first row",
    },
  },
};
export const Query: Story = {
  args: {
    icon: "list",
    name: "No orders without a customer",
    description: "This query must return no rows",
    data: {
      format: "sql",
      sql: "SELECT id\nFROM orders\nWHERE customer_id IS NULL",
    },
  },
};
