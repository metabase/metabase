import type {
  CardTest,
  DataTestRunDetail,
  RunTransformTestResponse,
} from "metabase-types/api";
import {
  createMockCardTest,
  createMockDataTestRunDetail,
} from "metabase-types/api/mocks";

import { getReadableFailure } from "./prompt-access";

const RESULT: RunTransformTestResponse = {
  status: "failed",
  tables: { source: "internal_table" },
  expectations: [
    { name: "Unrelated check", type: "empty", status: "passed" },
    {
      name: "Has an owner",
      type: "empty",
      status: "failed",
      columns: [{ name: "lead", database_type: "text" }],
      sample: [{ lead: "private row" }],
      truncated: 0,
    },
  ],
};

const RUN = createMockDataTestRunDetail({
  id: 42,
  test_type: "card",
  test_id: 7,
  status: "failed",
  result: RESULT,
});
const TEST = createMockCardTest({
  id: 7,
  name: "Project score",
  last_run: RUN,
});

type SetupOpts = {
  run?: Partial<DataTestRunDetail>;
  test?: Partial<CardTest>;
};

function setup({ run, test }: SetupOpts = {}) {
  return getReadableFailure({
    testType: "card",
    test: { ...TEST, ...test },
    run: { ...RUN, ...run },
  });
}

describe("getReadableFailure", () => {
  it("returns only the test identity and failed expectation names", () => {
    expect(setup()).toEqual({
      testName: TEST.name,
      testEntityId: TEST.entity_id,
      failedExpectations: ["Has an owner"],
    });
  });

  it.each([
    { test: { name: "" } },
    { test: { entity_id: "" } },
    { test: { entity_id: "line\nbreak" } },
    { test: { entity_id: "a".repeat(1000) } },
    { test: { last_run: null } },
    { test: { last_run: { ...RUN, id: 43 } } },
    { test: { last_run: { ...RUN, status: "passed" } } },
    { test: { last_run: { ...RUN, test_type: "transform" } } },
    { test: { last_run: { ...RUN, test_id: 8 } } },
    { run: { test_id: 8 } },
    { run: { test_type: "transform" } },
    { run: { can_read_result: false } },
    { run: { result: null } },
    {
      run: {
        result: {
          "error-code": "permission-denied",
          message: "Permission denied",
        },
      },
    },
    { run: { status: "passed" } },
    { run: { result: { ...RESULT, expectations: [] } } },
    { run: { result: { ...RESULT, status: "passed" } } },
  ] satisfies SetupOpts[])(
    "withholds stale, unreadable or unrelated failures %#",
    (options) => {
      expect(setup(options)).toBeNull();
    },
  );
});
