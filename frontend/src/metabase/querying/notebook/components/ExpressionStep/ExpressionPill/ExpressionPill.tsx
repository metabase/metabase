import { useMergedRef } from "@mantine/hooks";
import cx from "classnames";
import { type Ref, forwardRef } from "react";
import { t } from "ttag";

import {
  Box,
  Ellipsified,
  Flex,
  Icon,
  Tooltip,
  UnstyledButton,
} from "metabase/ui";

import {
  ExpressionNameInput,
  type PillRename,
  useClausePill,
} from "../../ClauseStep";
import { PILL_HEIGHT, PILL_MARGIN } from "../constants";

import S from "./ExpressionPill.module.css";

type ExpressionPillProps = {
  name: string;
  isPlaceholder?: boolean;
  isSelected?: boolean;
  hasUnappliedChanges?: boolean;
  readOnly?: boolean;
  rename?: PillRename;
  onOpen?: () => void;
  onRemove?: () => void;
};

/**
 * Removing the column drops a name that is still being typed, so that the field can't
 * rename the column after it is gone, or another column that takes its place.
 */
export const ExpressionPill = forwardRef(function ExpressionPill(
  {
    name,
    isPlaceholder = false,
    isSelected = false,
    hasUnappliedChanges = false,
    readOnly = false,
    rename,
    onOpen,
    onRemove,
  }: ExpressionPillProps,
  ref: Ref<HTMLDivElement>,
) {
  const {
    pillRef,
    isRenaming,
    description,
    descriptionId,
    dropRename,
    handleRename,
    handleRenameClose,
    handleKeyDown,
    pillProps,
  } = useClausePill({
    isSelected,
    rename,
    renamedItem: "column",
    renameKeyTarget: "pill-and-controls",
    onOpen,
  });
  const mergedRef = useMergedRef(pillRef, ref);
  const isInteractive = !readOnly;

  const handleRemove = () => {
    dropRename();
    onRemove?.();
  };

  return (
    <Flex
      ref={mergedRef}
      className={cx(S.pill, {
        [S.isSelected]: isSelected,
        [S.isRenaming]: isRenaming,
        [S.isReadOnly]: readOnly,
      })}
      align="center"
      gap="sm"
      maw="100%"
      h={PILL_HEIGHT}
      m={PILL_MARGIN}
      pl="0.375rem"
      pr="0.625rem"
      c="text-primary-inverse"
      fz="md"
      fw="bold"
      lh={1.22}
      role={isInteractive ? "group" : undefined}
      aria-label={isInteractive ? name : undefined}
      aria-current={isSelected ? "true" : undefined}
      tabIndex={isInteractive ? 0 : undefined}
      data-testid="expression-pill"
      {...pillProps}
      onKeyDown={isInteractive ? handleKeyDown : undefined}
    >
      {description !== undefined && (
        <Box component="span" id={descriptionId} hidden>
          {description}
        </Box>
      )}
      {hasUnappliedChanges && (
        <Tooltip label={t`This formula has changes that aren't applied yet`}>
          <Box
            component="span"
            className={S.unsavedDot}
            w="0.375rem"
            h="0.375rem"
            role="img"
            aria-label={t`Unapplied changes`}
          />
        </Tooltip>
      )}
      <Flex
        component="span"
        className={cx(S.name, {
          [S.isPlaceholder]: isPlaceholder && !isRenaming,
        })}
        align="center"
        miw={0}
        h="1.5rem"
        px="0.25rem"
      >
        {rename !== undefined && isRenaming ? (
          <ExpressionNameInput
            name={name}
            initialValue={isPlaceholder ? "" : rename.name}
            onRename={handleRename}
            onClose={handleRenameClose}
          />
        ) : (
          <Ellipsified fw="inherit" tooltip={name}>
            {name}
          </Ellipsified>
        )}
      </Flex>
      {onRemove != null && (
        <UnstyledButton
          className={S.remove}
          w="1.5rem"
          h="1.5rem"
          // the hover box reaches past the 16px glyph, which keeps its place in the design
          mx="-0.25rem"
          aria-label={t`Remove ${name}`}
          // keeps the focus in an open name field, whose blur would rename the column
          onMouseDown={
            isRenaming ? (event) => event.preventDefault() : undefined
          }
          onClick={handleRemove}
        >
          <Icon name="close" size={16} />
        </UnstyledButton>
      )}
    </Flex>
  );
});
