import { Children, type ReactNode, useMemo } from "react";

import { Markdown } from "metabase/common/components/Markdown";

import { HighlightExpressionSource } from "../HighlightExpression";

type FunctionMarkdownProps = {
  children: string;
  argClassName?: string;
};

/**
 * Descriptions mark argument names as `$name`. With `argClassName`, an argument name renders as
 * plain code with that class, and otherwise as a highlighted expression.
 */
export function FunctionMarkdown({
  children,
  argClassName,
}: FunctionMarkdownProps) {
  const components = useMemo(
    () => ({
      code: ({ children }: { children: ReactNode }) => (
        <FunctionCode argClassName={argClassName}>{children}</FunctionCode>
      ),
    }),
    [argClassName],
  );
  return <Markdown components={components}>{children}</Markdown>;
}

function FunctionCode({
  children,
  argClassName,
}: {
  children: ReactNode;
  argClassName?: string;
}) {
  const parts = Children.toArray(children);
  if (!parts.every((part) => typeof part === "string")) {
    return <code>{parts}</code>;
  }
  const source = parts.join("");
  const isArgument = source.startsWith("$");
  if (isArgument && argClassName !== undefined) {
    return <code className={argClassName}>{source.slice(1)}</code>;
  }
  return (
    <HighlightExpressionSource
      inline
      expression={isArgument ? source.slice(1) : source}
    />
  );
}
