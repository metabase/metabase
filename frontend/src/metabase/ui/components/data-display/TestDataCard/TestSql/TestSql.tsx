import Syntax from "../../../../syntax/highlight.module.css";

import S from "./TestSql.module.css";

const TOKENS =
  /(--.*|'(?:[^']|'')*'|\b\d+(?:\.\d+)?\b|\b(?:select|from|where|case|when|then|else|end|with|as|join|on|group|order|by|having|limit|union|all|distinct|and|or|not|is|null|true|false)\b)/gi;

function tokenClass(token: string) {
  if (token.startsWith("--")) {
    return Syntax.comment;
  }
  if (token.startsWith("'")) {
    return Syntax.string;
  }
  return /^\d/.test(token) ? Syntax.number : Syntax.keyword;
}

interface TestSqlProps {
  sql: string;
}

export function TestSql({ sql }: TestSqlProps) {
  const lines = sql.split("\n");
  return (
    <pre className={S.code}>
      <code>
        {lines.map((line, index) => (
          <span className={S.line} key={index}>
            {line.split(TOKENS).map((token, part) =>
              part % 2 === 0 ? (
                token
              ) : (
                <span key={part} className={tokenClass(token)}>
                  {token}
                </span>
              ),
            )}
            {index < lines.length - 1 && "\n"}
          </span>
        ))}
      </code>
    </pre>
  );
}
