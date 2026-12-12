import { StreamLanguage, type StringStream } from "@codemirror/language";

type GraphqlState = { isInBlockString: boolean };

const KEYWORDS = new Set([
  "query",
  "mutation",
  "subscription",
  "fragment",
  "on",
  "schema",
  "extend",
  "scalar",
  "type",
  "interface",
  "union",
  "enum",
  "input",
  "directive",
  "implements",
  "repeatable",
]);

const BRACKETS: Record<string, string> = {
  "{": "brace",
  "}": "brace",
  "(": "paren",
  ")": "paren",
  "[": "squareBracket",
  "]": "squareBracket",
};

function readBlockString(stream: StringStream, state: GraphqlState) {
  while (!stream.eol()) {
    if (stream.match('\\"""')) {
      continue;
    }
    if (stream.match('"""')) {
      state.isInBlockString = false;
      break;
    }
    stream.next();
  }
  return "string";
}

function readString(stream: StringStream) {
  while (!stream.eol()) {
    const char = stream.next();
    if (char === "\\") {
      stream.next();
    } else if (char === '"') {
      break;
    }
  }
  return "string";
}

function getWordStyle(word: string) {
  if (KEYWORDS.has(word)) {
    return "keyword";
  }
  if (word === "true" || word === "false" || word === "null") {
    return "bool";
  }
  // types and operation names are capitalized by convention, fields and arguments aren't
  return /^[A-Z]/.test(word) ? "typeName" : "propertyName";
}

/** GraphQL for the code editor: enough to color a query, not to check it. */
export const graphqlLanguage = StreamLanguage.define<GraphqlState>({
  name: "graphql",
  startState: () => ({ isInBlockString: false }),
  token(stream, state) {
    if (state.isInBlockString) {
      return readBlockString(stream, state);
    }
    if (stream.eatSpace() || stream.eat(",")) {
      return null;
    }
    if (stream.match("#")) {
      stream.skipToEnd();
      return "comment";
    }
    if (stream.match('"""')) {
      state.isInBlockString = true;
      return readBlockString(stream, state);
    }
    if (stream.match('"')) {
      return readString(stream);
    }
    if (stream.match(/^-?\d+(\.\d+)?([eE][+-]?\d+)?/)) {
      return "number";
    }
    if (stream.match(/^\$[_A-Za-z]\w*/)) {
      return "variableName";
    }
    if (stream.match(/^@[_A-Za-z]\w*/)) {
      return "meta";
    }
    if (stream.match(/^[_A-Za-z]\w*/)) {
      return getWordStyle(stream.current());
    }
    const char = stream.next() ?? "";
    return BRACKETS[char] ?? "punctuation";
  },
  languageData: { commentTokens: { line: "#" } },
});
