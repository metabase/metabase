import type { StreamParser } from "@codemirror/language";

type GraphqlState = { isInBlockString: boolean };

const TOKENS: [RegExp, string][] = [
  [/^"(?:[^"\\]|\\.)*"?/, "string"],
  [/^#.*/, "comment"],
  [/^-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?/, "number"],
  [/^\$[_A-Za-z]\w*/, "variableName"],
  [/^@[_A-Za-z]\w*/, "meta"],
  [
    /^(?:query|mutation|subscription|fragment|on|schema|extend|scalar|type|interface|union|enum|input|directive|implements|repeatable)\b/,
    "keyword",
  ],
  [/^(?:true|false|null)\b/, "bool"],
  // types and operation names are capitalized by convention, fields and arguments aren't
  [/^[A-Z]\w*/, "typeName"],
  [/^[_a-z]\w*/, "propertyName"],
  [/^[{}]/, "brace"],
  [/^[()]/, "paren"],
  [/^[[\]]/, "squareBracket"],
];

/** GraphQL for the code editor: enough to color a query, not to check it. */
export const graphql = {
  name: "graphql",
  startState: () => ({ isInBlockString: false }),
  token(stream, state) {
    if (state.isInBlockString || stream.match('"""')) {
      // `\"""` is a quote inside the block string, not its end
      state.isInBlockString = !stream.match(
        /^(?:[^"\\]|\\"""|\\(?!""")|"(?!""))*"""/,
      );
      if (state.isInBlockString) {
        stream.skipToEnd();
      }
      return "string";
    }
    if (stream.eatSpace()) {
      return null;
    }
    const token = TOKENS.find(([pattern]) => stream.match(pattern));
    if (token === undefined) {
      stream.next();
      return null;
    }
    return token[1];
  },
  languageData: { commentTokens: { line: "#" } },
} satisfies StreamParser<GraphqlState>;
