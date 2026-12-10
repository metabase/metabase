import cx from "classnames";
import { type KeyboardEvent, type MouseEvent, useRef, useState } from "react";
import { t } from "ttag";

import { Ellipsified, Icon, Tooltip, UnstyledButton } from "metabase/ui";

import { ExpressionNameInput } from "../ExpressionNameInput";
import { useFocusAfterClose } from "../use-focus-after-close";

import S from "./ExpressionPill.module.css";
import { usePillClick } from "./use-pill-click";
import { getPillDescription } from "./utils";

export type ExpressionPillRename = {
  /** The name to edit. It can differ from the translated name that the pill shows. */
  name: string;
  /** Called before the name field opens. Return false to keep it closed. */
  onStart: () => boolean;
  onRename: (name: string) => void;
};

type ExpressionPillProps = {
  name: string;
  /** True when the name only stands in for one the column doesn't have yet. */
  isPlaceholder?: boolean;
  /** True while the column's formula is open in the editor. */
  isSelected?: boolean;
  hasUnsavedChanges?: boolean;
  readOnly?: boolean;
  rename?: ExpressionPillRename;
  onOpen?: () => void;
  onRemove?: () => void;
};

/**
 * A custom column. A click opens its formula, a double-click or F2 renames it.
 * The pill is a tab stop, and Enter or Space opens the formula.
 *
 * Removing the column drops a name that is still being typed, so that the field can't
 * rename the column after it is gone, or another column that takes its place.
 */
export function ExpressionPill({
  name,
  isPlaceholder = false,
  isSelected = false,
  hasUnsavedChanges = false,
  readOnly = false,
  rename,
  onOpen,
  onRemove,
}: ExpressionPillProps) {
  const pillRef = useFocusAfterClose<HTMLDivElement>(isSelected);
  const [isRenaming, setIsRenaming] = useState(false);
  const isRenameDroppedRef = useRef(false);
  const handleClick = usePillClick(isRenaming ? undefined : onOpen);
  const isInteractive = !readOnly;

  const startRename = () => {
    if (rename?.onStart()) {
      isRenameDroppedRef.current = false;
      setIsRenaming(true);
    }
  };

  const handleRename = (nextName: string) => {
    if (!isRenameDroppedRef.current) {
      rename?.onRename(nextName);
    }
  };

  const handleRemove = () => {
    if (isRenaming) {
      isRenameDroppedRef.current = true;
      setIsRenaming(false);
    }
    onRemove?.();
  };

  const handleDoubleClick = (event: MouseEvent<HTMLDivElement>) => {
    const isOnButton =
      event.target instanceof Element && event.target.closest("button") != null;
    if (!isRenaming && !isOnButton) {
      startRename();
    }
  };

  const handleRenameClose = (moveFocus: boolean) => {
    setIsRenaming(false);
    if (moveFocus) {
      pillRef.current?.focus();
    }
  };

  const handleKeyDown = (event: KeyboardEvent<HTMLDivElement>) => {
    const isPillFocused = event.target === event.currentTarget;
    if (rename != null && event.key === "F2") {
      event.preventDefault();
      startRename();
    } else if (
      onOpen != null &&
      isPillFocused &&
      (event.key === "Enter" || event.key === " ")
    ) {
      event.preventDefault();
      onOpen();
    }
  };

  return (
    <div
      ref={pillRef}
      className={cx(S.pill, {
        [S.isSelected]: isSelected,
        [S.isRenaming]: isRenaming,
        [S.isReadOnly]: readOnly,
      })}
      role={isInteractive ? "group" : undefined}
      aria-label={isInteractive ? name : undefined}
      aria-description={getPillDescription(onOpen != null, rename != null)}
      aria-current={isSelected ? "true" : undefined}
      aria-keyshortcuts={rename != null ? "F2" : undefined}
      tabIndex={isInteractive ? 0 : undefined}
      data-testid="expression-pill"
      onClick={handleClick}
      onDoubleClick={rename != null ? handleDoubleClick : undefined}
      onKeyDown={isInteractive ? handleKeyDown : undefined}
    >
      {hasUnsavedChanges && (
        <Tooltip label={t`This formula has changes that aren't applied yet`}>
          <span
            className={S.unsavedDot}
            role="img"
            aria-label={t`Unapplied changes`}
          />
        </Tooltip>
      )}
      <span
        className={cx(S.name, {
          [S.isPlaceholder]: isPlaceholder && !isRenaming,
        })}
      >
        {rename != null && isRenaming ? (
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
      </span>
      {onRemove != null && (
        <UnstyledButton
          className={S.remove}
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
    </div>
  );
}
