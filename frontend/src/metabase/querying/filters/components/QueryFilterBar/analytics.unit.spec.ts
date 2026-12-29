import type { FilterTree } from "metabase/filter-bar";

import { getFilterChanges } from "./analytics";

const leaf = (filter: string): FilterTree<string> => ({ type: "leaf", filter });

const and = (...children: FilterTree<string>[]): FilterTree<string> => ({
  type: "and",
  children,
});

const or = (...children: FilterTree<string>[]): FilterTree<string> => ({
  type: "or",
  children,
});

const NO_CHANGES = {
  added: [],
  edited: [],
  removed: [],
  isOrAdded: false,
};

describe("getFilterChanges", () => {
  it("finds no changes between the same filters", () => {
    expect(
      getFilterChanges(
        [and(leaf("a"), leaf("b"))],
        [and(leaf("a"), leaf("b"))],
      ),
    ).toEqual(NO_CHANGES);
  });

  it("finds an added filter with the index of its tree", () => {
    expect(
      getFilterChanges(
        [and(leaf("a")), and()],
        [and(leaf("a")), and(leaf("b"))],
      ),
    ).toEqual({
      ...NO_CHANGES,
      added: [{ filter: "b", treeIndex: 1 }],
    });
  });

  it("returns an edited filter as it was before the edit", () => {
    expect(
      getFilterChanges(
        [and(leaf("a"), leaf("b"))],
        [and(leaf("a"), leaf("c"))],
      ),
    ).toEqual({
      ...NO_CHANGES,
      edited: [{ filter: "b", treeIndex: 0 }],
    });
  });

  it("finds a removed filter", () => {
    expect(
      getFilterChanges([and(leaf("a"), leaf("b"))], [and(leaf("a"))]),
    ).toEqual({
      ...NO_CHANGES,
      removed: [{ filter: "b", treeIndex: 0 }],
    });
  });

  it("finds every filter removed at once", () => {
    expect(getFilterChanges([and(leaf("a")), and(leaf("b"))], [])).toEqual({
      ...NO_CHANGES,
      removed: [
        { filter: "a", treeIndex: 0 },
        { filter: "b", treeIndex: 1 },
      ],
    });
  });

  it("finds a nested OR", () => {
    const nestedOr = and(leaf("a"), or(leaf("b"), leaf("c")));

    expect(
      getFilterChanges([and(leaf("a"), leaf("b"), leaf("c"))], [nestedOr]),
    ).toEqual({
      ...NO_CHANGES,
      isOrAdded: true,
    });
  });

  it("does not report another OR", () => {
    expect(
      getFilterChanges(
        [or(leaf("a"), leaf("b"))],
        [or(leaf("a"), leaf("b"), leaf("c"))],
      ),
    ).toEqual({
      ...NO_CHANGES,
      added: [{ filter: "c", treeIndex: 0 }],
    });
  });
});
