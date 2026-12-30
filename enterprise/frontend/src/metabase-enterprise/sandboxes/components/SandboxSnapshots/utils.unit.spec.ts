import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type { RereadSandboxSnapshotsResponse } from "metabase-types/api";
import { createMockSandboxQuestion } from "metabase-types/api/mocks";
import { PEOPLE_ID } from "metabase-types/api/mocks/presets";

import { canReread, getRereadSnapshots, getSnapshotRows } from "./utils";

const createReread = (
  opts: Partial<RereadSandboxSnapshotsResponse>,
): RereadSandboxSnapshotsResponse => ({
  questions: [],
  query: Lib.toJsQuery(
    Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [{ source: { type: "table", id: PEOPLE_ID } }],
    }),
  ),
  replacements: {},
  added: [],
  dropped: [],
  ...opts,
});

describe("getSnapshotRows", () => {
  it("should put each snapshot under the snapshot that reads it", () => {
    const lowest = createMockSandboxQuestion({ id: 3, name: "lowest" });
    const lower = createMockSandboxQuestion({
      id: 2,
      name: "lower",
      question_ids: [3],
    });
    const other = createMockSandboxQuestion({ id: 4, name: "other" });
    const upper = createMockSandboxQuestion({
      id: 1,
      name: "upper",
      question_ids: [2],
    });

    expect(
      getSnapshotRows([lowest, other, lower, upper]).map((row) => [
        row.snapshot.name,
        row.depth,
      ]),
    ).toEqual([
      ["other", 0],
      ["upper", 0],
      ["lower", 1],
      ["lowest", 2],
    ]);
  });

  it("should list a snapshot that two snapshots read once", () => {
    const shared = createMockSandboxQuestion({ id: 3, name: "shared" });
    const first = createMockSandboxQuestion({
      id: 1,
      name: "first",
      question_ids: [3],
    });
    const second = createMockSandboxQuestion({
      id: 2,
      name: "second",
      question_ids: [3],
    });

    expect(
      getSnapshotRows([first, second, shared]).map((row) => [
        row.snapshot.name,
        row.depth,
      ]),
    ).toEqual([
      ["first", 0],
      ["shared", 1],
      ["second", 0],
    ]);
  });
});

describe("canReread", () => {
  it.each([
    { state: "changed", expected: true },
    { state: "current", expected: false },
    { state: "archived", expected: false },
    { state: "deleted", expected: false },
    { state: undefined, expected: false },
  ] as const)(
    "should be $expected for a snapshot in state $state",
    ({ state, expected }) => {
      expect(canReread(createMockSandboxQuestion({ state }))).toBe(expected);
    },
  );

  it("should be false for a changed snapshot whose source question cannot be copied", () => {
    expect(
      canReread(
        createMockSandboxQuestion({
          state: "changed",
          reread_error: { error_code: "missing-question", message: "Gone" },
        }),
      ),
    ).toBe(false);
  });
});

describe("getRereadSnapshots", () => {
  const lower = createMockSandboxQuestion({ id: 2, name: "lower" });
  const lowerCopy = createMockSandboxQuestion({ id: 20, name: "lower copy" });
  const upperCopy = createMockSandboxQuestion({
    id: 10,
    name: "upper copy",
    question_ids: [20],
  });

  it("should swap the replaced snapshots for the copies, and leave out the dropped ones", () => {
    const kept = createMockSandboxQuestion({ id: 1, name: "kept" });
    const replaced = createMockSandboxQuestion({
      id: 2,
      name: "replaced",
      question_ids: [3],
    });
    const dropped = createMockSandboxQuestion({ id: 3, name: "dropped" });
    const copy = createMockSandboxQuestion({
      id: 20,
      name: "copy",
      question_ids: [21],
    });
    const added = createMockSandboxQuestion({ id: 21, name: "added" });

    expect(
      getRereadSnapshots(
        [kept, replaced, dropped],
        createReread({
          questions: [copy, added],
          replacements: { "2": 20 },
          added: [21],
          dropped: [3],
        }),
        [2],
        [1, 20],
      ).map((snapshot) => snapshot.name),
    ).toEqual(["kept", "copy", "added"]);
  });

  it("should leave out a fresh copy that the query no longer reads", () => {
    const upper = createMockSandboxQuestion({
      id: 1,
      name: "upper",
      question_ids: [2],
    });

    expect(
      getRereadSnapshots(
        [upper, lower],
        createReread({
          questions: [{ ...upperCopy, question_ids: [] }, lowerCopy],
          replacements: { "1": 10, "2": 20 },
          dropped: [2],
        }),
        [1, 2],
        [10],
      ).map((snapshot) => snapshot.name),
    ).toEqual(["upper copy"]);
  });

  it.each([
    { state: "changed", reread_error: undefined },
    { state: "archived", reread_error: undefined },
    {
      state: "changed",
      reread_error: { error_code: "missing-question", message: "Gone" },
    },
  ] as const)(
    "should keep the state $state of a snapshot that only reads a re-read one",
    (mark) => {
      const upper = createMockSandboxQuestion({
        id: 1,
        name: "upper",
        question_ids: [2],
        ...mark,
      });

      const [freshLower, repointed] = getRereadSnapshots(
        [upper, { ...lower, state: "changed" }],
        createReread({
          questions: [lowerCopy, upperCopy],
          replacements: { "1": 10, "2": 20 },
        }),
        [2],
        [10],
      );

      expect(freshLower).toEqual(lowerCopy);
      expect(repointed).toMatchObject({ id: 10, ...mark });
    },
  );
});
