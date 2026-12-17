import type { Meta, StoryObj } from "@storybook/react";

import { Stack, TestResultSummary, TestResultTree } from "metabase/ui";

const meta = {
  title: "Components/Data display/TestResultTree",
  component: TestResultTree,
  args: {
    labels: {
      tree: "Test results",
      name: "Test",
      status: "Status",
      duration: "Duration",
      message: "Last run",
    },
    rows: [
      {
        id: "orders",
        name: "Orders",
        icon: "app",
        count: "2 tests",
        outcomes: ["passed", "failed"],
        children: [
          {
            id: "totals",
            name: "Order totals",
            icon: "folder",
            count: "2 tests",
            outcomes: ["passed", "failed"],
            children: [
              {
                id: "valid",
                name: "Totals match",
                status: "Passed",
                outcome: "passed",
                duration: "35 ms",
                message: "Today, 09:30",
                action: { kind: "open", title: "Open test", href: "#totals" },
                result: { href: "#run-1" },
              },
              {
                id: "failed",
                name: "Refunds are excluded",
                status: "Failed",
                outcome: "failed",
                duration: "28 ms",
                message: "Today, 09:30",
                action: { kind: "open", title: "Open test", href: "#refunds" },
                result: { href: "#run-2" },
              },
            ],
          },
          {
            id: "customers",
            name: "Customers",
            icon: "table",
            status: "Unsupported",
            muted: true,
          },
        ],
      },
    ],
  },
} satisfies Meta<typeof TestResultTree>;
export default meta;

export const Default: StoryObj<typeof meta> = {
  render: (props) => (
    <Stack>
      <TestResultSummary outcomes={["passed", "failed"]} />
      <TestResultTree {...props} />
    </Stack>
  ),
};
