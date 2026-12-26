import cx from "classnames";

import type * as Lib from "metabase-lib";

type FunctionSignatureProps = {
  displayName: string;
  args: Lib.ClauseArgDefinition[];
  argClassName: string;
  activeArgClassName?: string;
  activeArgIndex?: number;
};

export function FunctionSignature({
  displayName,
  args,
  argClassName,
  activeArgClassName,
  activeArgIndex = -1,
}: FunctionSignatureProps) {
  return (
    <>
      {displayName}(
      {args.map(({ name }, index) => (
        <span key={index}>
          <span
            className={cx(
              argClassName,
              isActiveArgument(args, index, activeArgIndex) &&
                activeArgClassName,
            )}
          >
            {name}
          </span>
          {index < args.length - 1 && ", "}
        </span>
      ))}
      )
    </>
  );
}

/** The `…` argument is active for every argument after the listed ones. */
function isActiveArgument(
  args: Lib.ClauseArgDefinition[],
  index: number,
  activeArgIndex: number,
) {
  const isRepeated = args[index].name === "…" && activeArgIndex >= args.length;
  return index === activeArgIndex || isRepeated;
}
