import cx from "classnames";
import { type MouseEvent, useEffect, useRef } from "react";

import { QueryColumnInfoIcon } from "metabase/common/components/MetadataInfo/QueryColumnInfoIcon";
import {
  EXPRESSION_LIST_COMPLETION_TYPE,
  type ExpressionSuggestion,
  type FunctionSummaryOptions,
  getFunctionSummary,
} from "metabase/querying/expressions";
import { Box, Flex, Icon } from "metabase/ui";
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

  const handleMouseDown = (event: MouseEvent<HTMLElement>) => {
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
  const hasDescription = !isEmpty(description);

  return (
    <Flex
      ref={ref}
      component="li"
      role="option"
      aria-selected={isSelected}
      className={S.item}
      align="center"
      gap={7}
      mih="2rem"
      px="sm"
      flex="none"
      onMouseDown={handleMouseDown}
    >
      <Flex
        component="span"
        align="center"
        gap="sm"
        miw={0}
        flex={hasDescription ? "0 0 12.5rem" : 1}
        className={cx(S.name, {
          [S.columnName]: !isEmpty(column),
          [S.textName]: option.type === EXPRESSION_LIST_COMPLETION_TYPE,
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
        <Box component="span" className={S.label}>
          <MatchText
            className={S.matchText}
            text={column?.name ?? option.displayLabel ?? option.label}
            ranges={column?.matches ?? option.matches}
          />
          {!isEmpty(option.clauseName) && (
            <Box component="span" className={S.parens}>
              ()
            </Box>
          )}
        </Box>
      </Flex>
      {hasDescription && (
        <Box
          component="span"
          flex={1}
          miw={0}
          fz="sm"
          lh="sm"
          className={S.description}
        >
          {description}
        </Box>
      )}
      {!isEmpty(option.matchedAlias) && (
        <Box component="span" ml="auto" pl="0.75rem" fz="sm" className={S.hint}>
          {option.matchedAlias}
        </Box>
      )}
    </Flex>
  );
}
