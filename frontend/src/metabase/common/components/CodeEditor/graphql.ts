/** GraphQL for the code editor, as `simpleMode` of `@codemirror/legacy-modes` reads it: enough to color a query. */
export const graphql = {
  start: [
    { regex: /"""/, token: "string", next: "blockString" },
    { regex: /"(?:[^"\\]|\\.)*"?/, token: "string" },
    { regex: /#.*/, token: "comment" },
    { regex: /-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?/, token: "number" },
    { regex: /\$[_A-Za-z]\w*/, token: "variableName" },
    { regex: /@[_A-Za-z]\w*/, token: "meta" },
    {
      regex:
        /(?:query|mutation|subscription|fragment|on|schema|extend|scalar|type|interface|union|enum|input|directive|implements|repeatable)\b/,
      token: "keyword",
    },
    { regex: /(?:true|false|null)\b/, token: "bool" },
    // types and operation names are capitalized by convention, fields and arguments aren't
    { regex: /[A-Z]\w*/, token: "typeName" },
    { regex: /[_a-z]\w*/, token: "propertyName" },
    { regex: /[{}]/, token: "brace" },
    { regex: /[()]/, token: "paren" },
    { regex: /[[\]]/, token: "squareBracket" },
  ],
  blockString: [
    // `\"""` is a quote inside the block string, not its end
    {
      regex: /(?:[^"\\]|\\"""|\\(?!""")|"(?!""))*"""/,
      token: "string",
      next: "start",
    },
    { regex: /.*/, token: "string" },
  ],
  languageData: { name: "graphql", commentTokens: { line: "#" } },
};
