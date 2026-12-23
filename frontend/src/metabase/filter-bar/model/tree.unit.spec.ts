import { and, leaf, or } from "../test-utils";

import { removeFilter } from "./tree";

describe("removeFilter", () => {
  it("removes the filter from an AND", () => {
    expect(removeFilter(and(leaf("A"), leaf("B")), "A")).toEqual(
      and(leaf("B")),
    );
  });

  it("removes the whole OR that has the filter", () => {
    expect(removeFilter(and(leaf("C"), or(leaf("A"), leaf("B"))), "A")).toEqual(
      and(leaf("C")),
    );
  });

  it("keeps the rest of an AND inside an OR", () => {
    expect(removeFilter(or(and(leaf("A"), leaf("C")), leaf("B")), "A")).toEqual(
      or(and(leaf("C")), leaf("B")),
    );
  });

  it("removes the whole OR when the filter is alone in an AND inside it", () => {
    expect(removeFilter(or(and(leaf("A")), leaf("B")), "A")).toBeNull();
  });

  it("returns null when nothing is left", () => {
    expect(removeFilter(or(leaf("A"), leaf("B")), "A")).toBeNull();
    expect(removeFilter(leaf("A"), "A")).toBeNull();
  });

  it("removes every occurrence of the filter", () => {
    expect(removeFilter(and(leaf("A"), leaf("B"), leaf("A")), "A")).toEqual(
      and(leaf("B")),
    );
  });

  it("keeps the tree when the filter is not in it", () => {
    const tree = and(leaf("A"), or(leaf("B"), leaf("C")));

    expect(removeFilter(tree, "D")).toEqual(tree);
  });
});
