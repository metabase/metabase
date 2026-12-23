import {
  AND,
  CLOSE,
  OPEN,
  OR,
  TEST_ADAPTER,
  and,
  createTestPill,
  leaf,
  or,
  pill,
} from "../test-utils";
import type { FilterBarAdapter, FilterTrees } from "../types";

import type { TokensByTree } from "./tokens";
import { treesToTokens } from "./tree-to-tokens";

const A = pill("A");
const B = pill("B");
const C = pill("C");
const D = pill("D");
const E = pill("E");

describe("treesToTokens", () => {
  it.each<[string, FilterTrees<string>, TokensByTree<string>]>([
    ["no filters", [], []],
    ["one filter", [leaf("A")], [[A]]],
    [
      "or inside and gets parentheses",
      [and(leaf("A"), or(leaf("B"), leaf("C")))],
      [[A, AND, OPEN, B, OR, C, CLOSE]],
    ],
    [
      "and inside or gets parentheses",
      [or(and(leaf("A"), leaf("B")), leaf("C"))],
      [[OPEN, A, AND, B, CLOSE, OR, C]],
    ],
    [
      "nested groups",
      [and(leaf("A"), or(leaf("B"), and(leaf("C"), or(leaf("D"), leaf("E")))))],
      [
        [
          A,
          AND,
          OPEN,
          B,
          OR,
          OPEN,
          C,
          AND,
          OPEN,
          D,
          OR,
          E,
          CLOSE,
          CLOSE,
          CLOSE,
        ],
      ],
    ],
    [
      "ands are hidden while the tree has no or",
      [and(leaf("A"), leaf("B"), leaf("C"))],
      [[A, B, C]],
    ],
    [
      "the same connective nested needs no parentheses",
      [or(leaf("A"), or(leaf("B"), leaf("C")))],
      [[A, OR, B, OR, C]],
    ],
    ["a group of one is unwrapped", [and(or(leaf("A")))], [[A]]],
    [
      "a group of one keeps the parentheses its child needs",
      [and(leaf("A"), or(or(leaf("B"), leaf("C"))))],
      [[A, AND, OPEN, B, OR, C, CLOSE]],
    ],
    ["empty groups are skipped", [and(leaf("A"), or(), and(or()))], [[A]]],
    [
      "each tree on its own",
      [or(leaf("A"), leaf("B")), leaf("C")],
      [[A, OR, B], [C]],
    ],
    [
      "empty trees are kept, so the caret can get into them",
      [leaf("A"), and(), and()],
      [[A], [], []],
    ],
  ])("%s", (_, trees, expected) => {
    expect(treesToTokens(trees, TEST_ADAPTER)).toEqual(expected);
  });

  it("builds each pill with the adapter of its tree", () => {
    const adapter: FilterBarAdapter<string> = {
      ...TEST_ADAPTER,
      tree: (index) => ({
        ...TEST_ADAPTER.tree(index),
        toPill: (filter) => createTestPill(`${filter}@${index}`),
      }),
    };

    const trees: FilterTrees<string> = [leaf("A"), leaf("B"), leaf("C")];

    const tokens = treesToTokens(trees, adapter);

    expect(tokens).toEqual([
      [{ type: "pill", filter: "A", content: createTestPill("A@0") }],
      [{ type: "pill", filter: "B", content: createTestPill("B@1") }],
      [{ type: "pill", filter: "C", content: createTestPill("C@2") }],
    ]);
  });

  it("gives each bool op its own object", () => {
    const [tokens] = treesToTokens(
      [or(leaf("A"), leaf("B"), leaf("C"))],
      TEST_ADAPTER,
    );
    expect(tokens[1]).not.toBe(tokens[3]);
  });
});
