import { getMBQLName } from "./clause";
import {
  BOOLEAN,
  END_OF_INPUT,
  FIELD,
  IDENTIFIER,
  LOGICAL_AND,
  LOGICAL_NOT,
  LOGICAL_OR,
  NUMBER,
  STRING,
  Token,
  lexify,
} from "./pratt";
import { unquoteString } from "./string";
import { parser } from "./tokenizer/parser";

export function enclosingFunction(doc: string, pos: number) {
  const tree = parser.parse(doc);

  const cursor = tree.cursor();
  let res = null;

  do {
    if (
      cursor.name === "CallExpression" &&
      cursor.from <= pos &&
      cursor.to >= pos
    ) {
      const value = doc.slice(cursor.from, cursor.to);
      const argsIndex = value.indexOf("(") ?? value.length;
      const structure = value.slice(0, argsIndex).trim();

      if (!value.includes("(")) {
        break;
      }

      const args =
        cursor.node.getChildren("ArgList")?.[0]?.getChildren("Arg") ?? [];
      const argIndex = args.findIndex(
        (arg) => arg.from <= pos && arg.to >= pos,
      );

      if (value.endsWith(")") && cursor.to === pos) {
        // do not show help when cursor is placed after closing )
        break;
      }

      const fn = getMBQLName(structure);
      if (fn) {
        res = {
          name: fn,
          from: cursor.from,
          to: cursor.to,
          arg:
            argIndex >= 0
              ? {
                  index: argIndex,
                  from: args[argIndex].from,
                  to: args[argIndex].to,
                }
              : null,
        };
      }
    }
  } while (cursor.next());

  return res;
}

/** Both are 1-based, matching the line numbers in the editor gutter. */
export function getLineAndColumn(
  source: string,
  pos: number,
): { line: number; column: number } {
  const precedingLines = source.slice(0, Math.max(pos, 0)).split("\n");
  const line = precedingLines.length;
  const column = precedingLines[line - 1].length + 1;
  return { line, column };
}

const NAME_WORDS = new Set([
  IDENTIFIER,
  NUMBER,
  BOOLEAN,
  LOGICAL_AND,
  LOGICAL_OR,
  LOGICAL_NOT,
]);

function isOpenField(token: Token) {
  return token.type === FIELD && !token.text.endsWith("]");
}

export function tokenAtPos(
  source: string,
  pos: number,
  matchesName?: (text: string) => boolean,
): Token | null {
  const tokens = lexify(source);
  const idx = tokens.findIndex(
    (token) => token.start <= pos && token.end >= pos,
  );
  if (idx === -1) {
    return null;
  }

  const token = tokens[idx];
  const prevToken = tokens[idx - 1];

  if (token.type === END_OF_INPUT) {
    return null;
  }

  if (prevToken && prevToken.type === STRING && prevToken.length === 1) {
    // dangling single- or double-quote
    return null;
  }

  if (!NAME_WORDS.has(token.type)) {
    return token;
  }

  // Extend left from the cursor word. Across a keyword or number, require
  // an open bracket or a matching name so a formula operator stays in place.
  let first = token;
  let identifiersOnly = token.type === IDENTIFIER;
  for (let i = idx - 1; i >= 0; i--) {
    const previous = tokens[i];
    const openField = isOpenField(previous);
    if (
      (!openField && !NAME_WORDS.has(previous.type) && previous.text !== "→") ||
      !/^[ \t]*$/.test(source.slice(previous.end, tokens[i + 1].start))
    ) {
      break;
    }
    identifiersOnly &&= previous.type === IDENTIFIER;
    if (
      openField ||
      identifiersOnly ||
      matchesName?.(source.slice(previous.start, token.end))
    ) {
      first = previous;
    }
    if (openField) {
      break;
    }
  }

  if (first === token) {
    return token;
  }
  const text = source.slice(first.start, token.end);
  return new Token({
    type: first.type === FIELD ? FIELD : IDENTIFIER,
    start: first.start,
    end: token.end,
    text,
    value: first.type === FIELD ? unquoteString(text, "[") : text,
  });
}
