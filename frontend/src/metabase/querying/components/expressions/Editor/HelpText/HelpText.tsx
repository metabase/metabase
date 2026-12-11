import cx from "classnames";
import { type MouseEvent, useCallback } from "react";

import { hasRequiredFeature } from "metabase/databases";
import {
  expressionModeSupportsClause,
  getClauseDefinition,
  getHelpText,
} from "metabase/querying/expressions";
import { Box, Flex, Icon, UnstyledButton } from "metabase/ui";
import type * as Lib from "metabase-lib";
import type { Database } from "metabase-types/api";

import { FunctionHelpBody, FunctionSignature } from "../../FunctionHelp";

import S from "./HelpText.module.css";

export type HelpTextProps = {
  open?: boolean;
  onToggle?: () => void;
  enclosingFunction?: {
    name: string;
    arg: {
      index: number;
    } | null;
  } | null;
  database: Pick<Database, "engine" | "features"> | undefined;
  reportTimezone?: string;
  expressionMode: Lib.ExpressionMode;
};

export function HelpText({
  open = true,
  onToggle,
  enclosingFunction,
  database,
  reportTimezone,
  expressionMode,
}: HelpTextProps) {
  const helpText =
    enclosingFunction && database
      ? getHelpText(enclosingFunction.name, database, reportTimezone)
      : null;

  const clause = helpText && getClauseDefinition(helpText.name);
  const isSupported =
    clause &&
    database != null &&
    hasRequiredFeature(database, clause?.requiresFeature) &&
    expressionModeSupportsClause(expressionMode, clause.name);

  const handleMouseDown = useCallback(
    (evt: MouseEvent<HTMLDivElement>) => {
      evt.stopPropagation();
      evt.preventDefault();
      onToggle?.();
    },
    [onToggle],
  );

  const handleContentMouseDown = useCallback(
    (evt: MouseEvent<HTMLDivElement>) => {
      evt.stopPropagation();
    },
    [],
  );

  if (!helpText || !clause || !isSupported) {
    return null;
  }

  const argIndex = enclosingFunction?.arg?.index ?? -1;

  return (
    <>
      <Flex
        className={S.usage}
        onMouseDown={handleMouseDown}
        data-testid="expression-helper-popover-structure"
        role={onToggle ? "button" : undefined}
      >
        <Box>
          <FunctionSignature
            displayName={helpText.displayName}
            args={helpText.args}
            argClassName={S.arg}
            activeArgClassName={S.active}
            activeArgIndex={argIndex}
          />
        </Box>
        {onToggle && (
          <UnstyledButton className={S.toggle} px="sm">
            <Icon
              name="chevronright"
              width={12}
              className={cx(S.chevron, { [S.open]: open })}
            />
          </UnstyledButton>
        )}
      </Flex>

      {open && (
        <Box
          className={S.info}
          data-testid="expression-helper"
          onMouseDown={handleContentMouseDown}
        >
          <FunctionHelpBody
            helpText={helpText}
            printWidth={50}
            classNames={{
              arg: S.arg,
              arguments: S.arguments,
              exampleTitle: S.title,
              link: S.documentationLink,
              linkIcon: S.documentationIcon,
            }}
          />
        </Box>
      )}
    </>
  );
}
