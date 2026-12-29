import { AND, CLOSE, OPEN, OR, createTestPill, pill } from "../test-utils";

import {
  type TokensByTree,
  applyImplicitAnds,
  isSameTokensByTree,
  pillToken,
} from "./tokens";

const A = pill("A");
const B = pill("B");
const C = pill("C");
const D = pill("D");

describe("isSameTokensByTree", () => {
  it("treats pills with the same filter as the same, even when they look different", () => {
    const filter = { id: 1 };
    const before = [[pillToken(filter, createTestPill("A"))]];
    const after = [[pillToken(filter, createTestPill("B"))]];
    expect(isSameTokensByTree(before, after)).toBe(true);
  });

  it("tells pills with different filters apart, even when they look the same", () => {
    const before = [[pillToken({ id: 1 }, createTestPill("A"))]];
    const after = [[pillToken({ id: 1 }, createTestPill("A"))]];
    expect(isSameTokensByTree(before, after)).toBe(false);
  });

  it.each<[string, TokensByTree<string>, TokensByTree<string>]>([
    ["no trees and one empty tree", [], [[]]],
    ["a tree and the same tree with an empty one after it", [[A]], [[A], []]],
  ])("treats as the same %s", (_, before, after) => {
    expect(isSameTokensByTree(before, after)).toBe(true);
  });

  it.each<[string, TokensByTree<string>, TokensByTree<string>]>([
    ["a different tree count", [[A]], [[A], [B]]],
    ["a different token count", [[A, B]], [[A]]],
    ["and and or", [[A, AND, B]], [[A, OR, B]]],
    ["a pill and an and", [[A, B]], [[A, AND]]],
  ])("tells apart %s", (_, before, after) => {
    expect(isSameTokensByTree(before, after)).toBe(false);
  });
});

describe("applyImplicitAnds", () => {
  it("hides ands while the tree has no or", () => {
    expect(applyImplicitAnds([[A, AND, B, AND, C]])).toEqual([[A, B, C]]);
  });

  it("writes out ands where operands touch once the tree has an or", () => {
    expect(applyImplicitAnds([[A, B, OR, C, OPEN, D, OR, A, CLOSE]])).toEqual([
      [A, AND, B, OR, C, AND, OPEN, D, OR, A, CLOSE],
    ]);
  });

  it.each([
    [
      "a close parenthesis and a pill",
      [OPEN, A, OR, B, CLOSE, C],
      [OPEN, A, OR, B, CLOSE, AND, C],
    ],
    [
      "two groups",
      [OPEN, A, OR, B, CLOSE, OPEN, C, OR, D, CLOSE],
      [OPEN, A, OR, B, CLOSE, AND, OPEN, C, OR, D, CLOSE],
    ],
  ])("writes out an and between %s", (_, tokens, expected) => {
    expect(applyImplicitAnds([tokens])).toEqual([expected]);
  });

  it("decides for each tree on its own", () => {
    expect(
      applyImplicitAnds([
        [A, B, OR, C],
        [D, AND, B],
      ]),
    ).toEqual([
      [A, AND, B, OR, C],
      [D, B],
    ]);
  });

  it("keeps the tokens that are already right", () => {
    const tokensByTree = [[A, AND, B, OR, C], [D]];
    const [rows, summary] = applyImplicitAnds(tokensByTree);
    expect(rows).toHaveLength(tokensByTree[0].length);
    expect(rows.every((token, index) => token === tokensByTree[0][index])).toBe(
      true,
    );
    expect(summary[0]).toBe(D);
  });
});
