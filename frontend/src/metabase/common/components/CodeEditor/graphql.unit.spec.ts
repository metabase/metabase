import { StringStream } from "@codemirror/language";
import { simpleMode } from "@codemirror/legacy-modes/mode/simple-mode";

import { graphql } from "./graphql";

const parser = simpleMode(graphql);

function tokenize(text: string): [string, string][] {
  const state = parser.startState?.(2);
  return text.split("\n").flatMap((line) => {
    const stream = new StringStream(line, 4, 2);
    const tokens: [string, string][] = [];
    while (!stream.eol()) {
      const style = parser.token(stream, state);
      if (style !== null) {
        tokens.push([stream.current(), style]);
      }
      stream.start = stream.pos;
    }
    return tokens;
  });
}

describe("graphql", () => {
  it("colors the parts of a query", () => {
    expect(
      tokenize(
        "query Issues($first: Int = 50) @cached {\n  issues(first: $first, done: false) { title } # open ones\n}",
      ),
    ).toEqual([
      ["query", "keyword"],
      ["Issues", "typeName"],
      ["(", "paren"],
      ["$first", "variableName"],
      ["Int", "typeName"],
      ["50", "number"],
      [")", "paren"],
      ["@cached", "meta"],
      ["{", "brace"],
      ["issues", "propertyName"],
      ["(", "paren"],
      ["first", "propertyName"],
      ["$first", "variableName"],
      ["done", "propertyName"],
      ["false", "bool"],
      [")", "paren"],
      ["{", "brace"],
      ["title", "propertyName"],
      ["}", "brace"],
      ["# open ones", "comment"],
      ["}", "brace"],
    ]);
  });

  it("keeps a block string open across lines, past an escaped quote", () => {
    expect(tokenize('"""a \\""" b\nc""" "d" Done')).toEqual([
      ['"""', "string"],
      ['a \\""" b', "string"],
      ['c"""', "string"],
      ['"d"', "string"],
      ["Done", "typeName"],
    ]);
  });
});
