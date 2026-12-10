import cx from "classnames";
import { type MouseEvent, useEffect, useRef } from "react";

import { QueryColumnInfoIcon } from "metabase/common/components/MetadataInfo/QueryColumnInfoIcon";
import {
  type ExpressionSuggestion,
  type FunctionSummaryOptions,
  getFunctionSummary,
} from "metabase/querying/expressions";
import { Icon } from "metabase/ui";
import { isEmpty } from "metabase/utils/validate";
import type * as Lib from "metabase-lib";

import { MatchText } from "../Listbox";

import S from "./SuggestionList.module.css";
import { getColumnParts } from "./utils";

export function SuggestionItem({
  option,
  index,
  isSelected,
  query,
  stageIndex,
  database,
  reportTimezone,
  onClick,
}: {
  option: ExpressionSuggestion;
  index: number;
  isSelected: boolean;
  query: Lib.Query;
  stageIndex: number;
  onClick: (index: number) => void;
} & FunctionSummaryOptions) {
  const ref = useRef<HTMLLIElement>(null);

  useEffect(() => {
    if (isSelected) {
      ref.current?.scrollIntoView({ block: "nearest" });
    }
  }, [isSelected]);

  const handleMouseDown = (event: MouseEvent<HTMLLIElement>) => {
    event.stopPropagation();
    event.preventDefault();
    onClick(index);
  };

  const column = !isEmpty(option.column)
    ? getColumnParts(query, stageIndex, option, option.column)
    : null;
  const description =
    column?.source ??
    (!isEmpty(option.clauseName)
      ? getFunctionSummary(option.clauseName, { database, reportTimezone })
      : undefined);

  return (
    <li
      ref={ref}
      role="option"
      aria-selected={isSelected}
      className={S.item}
      onMouseDown={handleMouseDown}
    >
      <span
        className={cx(S.name, {
          [S.withDescription]: !isEmpty(description),
          [S.columnName]: !isEmpty(column),
        })}
      >
        {!isEmpty(option.column) && (
          <QueryColumnInfoIcon
            query={query}
            stageIndex={stageIndex}
            column={option.column}
            position="top"
            className={cx(S.icon, S.columnIcon)}
          />
        )}
        {isEmpty(option.column) && (
          <Icon
            name={!isEmpty(option.clauseName) ? "function" : option.icon}
            className={cx(S.icon, {
              [S.functionIcon]: !isEmpty(option.clauseName),
            })}
          />
        )}
        <span className={S.label}>
          <MatchText
            className={S.matchText}
            text={column?.name ?? option.displayLabel ?? option.label}
            ranges={column?.matches ?? option.matches}
          />
          {!isEmpty(option.clauseName) && <span className={S.parens}>()</span>}
        </span>
      </span>
      {!isEmpty(description) && (
        <span className={S.description}>{description}</span>
      )}
      {!isEmpty(option.matchedAlias) && (
        <span className={S.hint}>{option.matchedAlias}</span>
      )}
    </li>
  );
}
