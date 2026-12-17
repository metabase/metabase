import * as Urls from "metabase/urls";
import {
  createMockActionDependencyNode,
  createMockActionDependencyNodeData,
  createMockActionTest,
  createMockCollectionItem,
  createMockDataApp,
  createMockDataAppDependencyNode,
  createMockDataTestRun,
  createMockDependencyEdge,
  createMockMeasureDependencyNode,
  createMockMeasureTest,
  createMockSegmentDependencyNode,
  createMockSegmentTest,
} from "metabase-types/api/mocks";

import { getDependencies, getDependencyTests, getOutcome } from "./utils";

describe("data app test dependencies", () => {
  it("uses graph edges for direct actions and keeps test types with overlapping IDs separate", () => {
    const app = createMockDataApp({ id: 1 });
    const dependencies = getDependencies(app, [], {
      nodes: [
        createMockDataAppDependencyNode({ id: app.id }),
        createMockActionDependencyNode({ id: 1 }),
        createMockSegmentDependencyNode({ id: 1 }),
        createMockMeasureDependencyNode({ id: 1 }),
      ],
      edges: [
        createMockDependencyEdge({
          from_entity_type: "data-app",
          to_entity_type: "action",
        }),
      ],
    });
    const rows = getDependencyTests(dependencies, {
      action: [
        createMockActionTest({
          name: "Save",
          last_run: createMockDataTestRun({
            test_type: "action",
            status: "timeout",
          }),
        }),
      ],
      segment: [createMockSegmentTest({ name: "Active", table: null })],
      measure: [
        createMockMeasureTest({
          name: "Revenue",
          last_run: createMockDataTestRun({
            id: 2,
            test_type: "measure",
            status: "passed",
          }),
        }),
      ],
      card: undefined,
      transform: undefined,
    });
    expect(rows).toHaveLength(3);
    expect(rows.find((row) => row.type === "action")).toMatchObject({
      scope: "direct",
      tests: [
        {
          name: "Save",
          type: "action",
          canRun: false,
          url: Urls.dataStudioActionTest(1, 1),
        },
      ],
    });
    expect(rows.find((row) => row.type === "segment")).toMatchObject({
      scope: "upstream",
      tests: [
        { name: "Active", type: "segment", url: undefined, canRun: false },
      ],
    });
    expect(rows.find((row) => row.type === "measure")).toMatchObject({
      scope: "upstream",
      tests: [{ name: "Revenue", type: "measure", canRun: true }],
    });
    expect(
      Object.fromEntries(
        rows.flatMap((row) =>
          row.tests.map((test) => [test.type, getOutcome(test)]),
        ),
      ),
    ).toEqual({
      action: "error",
      measure: "passed",
      segment: "none",
    });
    const tests = rows.flatMap((row) => row.tests);
    const active = tests.find((test) => test.type === "measure");
    expect(
      tests.filter((test) => getOutcome(test, active) === "running"),
    ).toEqual([active]);
  });

  it("marks implicit actions unsupported even when the collection lists them first", () => {
    const dependencies = getDependencies(
      createMockDataApp(),
      [
        createMockCollectionItem({ model: "action", id: 1 }),
        createMockCollectionItem({ model: "card", id: 2, archived: true }),
      ],
      {
        nodes: [
          createMockActionDependencyNode({
            id: 1,
            data: createMockActionDependencyNodeData({ type: "implicit" }),
          }),
        ],
        edges: [],
      },
    );
    expect(
      getDependencyTests(dependencies, {
        action: [],
        card: undefined,
        transform: undefined,
        segment: undefined,
        measure: undefined,
      }),
    ).toMatchObject([
      { type: "action", scope: "direct", emptyStatus: "unsupported" },
    ]);
  });
});
