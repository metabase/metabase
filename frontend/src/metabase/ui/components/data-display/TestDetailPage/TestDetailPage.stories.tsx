import type { Meta, StoryObj } from "@storybook/react";
import { useState } from "react";

import {
  TestDetailHeader,
  TestDetailPage,
  type TestDetailPageProps,
  TestOverview,
  TestRunDetail,
  TestRuns,
} from "metabase/ui";

const meta = {
  title: "Components/Data display/TestDetailPage",
  component: Example,
  args: { density: "regular" },
} satisfies Meta<typeof Example>;

export default meta;

type Story = StoryObj<typeof meta>;

export const Regular: Story = {};
export const Compact: Story = { args: { density: "compact" } };

function Example({ density }: Pick<TestDetailPageProps, "density">) {
  const [view, setView] = useState<"overview" | "runs" | "detail">("overview");
  const [statuses, setStatuses] = useState<string[]>([]);
  const [start, setStart] = useState<string>();
  const [end, setEnd] = useState<string>();
  const [ran, setRan] = useState(false);
  const hasRun = ran && (!statuses.length || statuses.includes("passed"));
  const options = [{ label: "Today", value: "today" }];
  const overview = {
    label: "Overview",
    href: "#overview",
    onNavigate: () => setView("overview"),
  };
  const runs = {
    label: "Runs",
    href: "#runs",
    onNavigate: () => setView("runs"),
  };
  const runLink = { href: "#run", onNavigate: () => setView("detail") };
  const runAction = { label: "Run now", onRun: () => setRan(true) };
  return (
    <TestDetailPage density={density}>
      <TestDetailHeader
        title="Orders have a customer"
        navigation={{
          active: view === "overview" ? "overview" : "runs",
          overview,
          runs,
        }}
      />
      {view === "overview" && (
        <TestOverview
          test={{
            description: "Every order must have a customer.",
            inputs: [
              {
                table: { schema: "public", name: "orders" },
                format: "rows",
                columns: [
                  { name: "id", cast_type: "integer" },
                  { name: "customer_id", cast_type: "integer" },
                ],
                rows: [{ id: 1, customer_id: 3 }],
              },
            ],
            expectations: [
              {
                type: "empty",
                name: "No missing customers",
                sql: "SELECT id FROM orders WHERE customer_id IS NULL",
              },
            ],
          }}
          runAction={runAction}
          lastRun={ran ? { status: "passed", runLink } : null}
        />
      )}
      {view === "runs" && (
        <TestRuns
          labels={{
            startedAt: "Started at",
            endedAt: "Ended at",
            status: "Status",
            duration: "Duration",
            table: "Test runs",
            empty: ran ? "No runs found" : "No runs yet",
            addFilter: "Add filter",
            updateFilter: "Update filter",
            clearFilter: "Clear filter",
          }}
          runAction={runAction}
          filters={{
            startedAt: { options, value: start, onChange: setStart },
            endedAt: { options, value: end, onChange: setEnd },
            status: {
              values: statuses,
              options: [
                { value: "passed", label: "Passed" },
                { value: "failed", label: "Failed" },
              ],
              onChange: setStatuses,
            },
          }}
          rows={
            hasRun
              ? [
                  {
                    id: 1,
                    startedAt: "Today",
                    endedAt: "Today",
                    duration: "105ms",
                    status: "Passed",
                    ...runLink,
                  },
                ]
              : []
          }
        />
      )}
      {view === "detail" && (
        <TestRunDetail
          title="Result"
          infoTitle="Info"
          info={[{ label: "Status", value: "Passed" }]}
          findings={[
            { name: "No missing customers", status: "Passed", ...overview },
          ]}
        />
      )}
    </TestDetailPage>
  );
}
