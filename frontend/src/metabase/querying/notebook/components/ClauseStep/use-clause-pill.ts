import {
  type KeyboardEvent,
  type MouseEvent,
  useId,
  useLayoutEffect,
  useRef,
  useState,
} from "react";

import { useClickOrDoubleClick } from "metabase/querying/common/hooks/use-click-or-double-click";
import * as Lib from "metabase-lib";

import { type PillKind, getPillDescription } from "./pill-description";
import { useFocusAfterClose } from "./use-focus-after-close";

export type PillRename = {
  /** The untranslated name. The pill can show a translated one. */
  name: string;
  /** Return false to keep the name field closed. */
  onStart: () => boolean;
  onRename: (name: string) => void;
};

type UseClausePillOptions = {
  isSelected: boolean;
  clause?: Lib.Clause;
  rename: PillRename | undefined;
  kind: PillKind;
  onOpen: (() => void) | undefined;
};

/**
 * The open and rename behavior of a clause pill. Enter or Space opens a pill that isn't
 * selected, and F2 or a double-click renames it. A click calls `onOpen` also on a selected
 * pill, so that the host can close it. With `rename`, a click waits until it can't become
 * a double-click.
 *
 * A rename ends without a change when the pill unmounts, after `dropRename`, or when
 * `clause` stops being the clause that the rename started on.
 */
export function useClausePill({
  isSelected,
  clause,
  rename,
  kind,
  onOpen,
}: UseClausePillOptions) {
  const pillRef = useFocusAfterClose<HTMLDivElement>(isSelected);
  const descriptionId = useId();
  const [isRenaming, setIsRenaming] = useState(false);
  const renamedClauseRef = useRef<Lib.Clause | undefined>(undefined);
  const isRenameDroppedRef = useRef(false);
  // a press on the pill blurs an open name field, and that press only ends the rename
  const isPressedWhileRenamingRef = useRef(false);
  const delayedOpen = useClickOrDoubleClick(isRenaming ? undefined : onOpen);
  const canRename = rename !== undefined;
  const description = getPillDescription({
    canOpen: onOpen !== undefined && !isSelected,
    canRename,
    kind,
  });

  useLayoutEffect(() => {
    const renamedClause = renamedClauseRef.current;
    const isClauseReplaced =
      renamedClause !== undefined &&
      (clause === undefined || !Lib.isSameClause(renamedClause, clause));
    if (isRenaming && isClauseReplaced) {
      isRenameDroppedRef.current = true;
      setIsRenaming(false);
    }
  }, [clause, isRenaming]);

  useLayoutEffect(
    () => () => {
      isRenameDroppedRef.current = true;
    },
    [],
  );

  const startRename = () => {
    if (rename?.onStart()) {
      renamedClauseRef.current = clause;
      isRenameDroppedRef.current = false;
      setIsRenaming(true);
    }
  };

  const dropRename = () => {
    if (isRenaming) {
      isRenameDroppedRef.current = true;
      setIsRenaming(false);
    }
  };

  const handleRename = (name: string) => {
    if (!isRenameDroppedRef.current) {
      rename?.onRename(name);
    }
  };

  const handleRenameClose = (moveFocus: boolean) => {
    setIsRenaming(false);
    if (moveFocus) {
      pillRef.current?.focus();
    }
  };

  const handleMouseDown = () => {
    isPressedWhileRenamingRef.current = isRenaming;
  };

  const handleDelayedClick =
    delayedOpen &&
    ((event: MouseEvent<HTMLElement>) => {
      const isRenameEnd = isPressedWhileRenamingRef.current;
      isPressedWhileRenamingRef.current = false;
      if (!isRenameEnd) {
        delayedOpen(event);
      }
    });

  const handleDoubleClick = (event: MouseEvent<HTMLElement>) => {
    const isOnControl =
      event.target instanceof Element &&
      event.target.closest("button, input") !== null;
    if (!isRenaming && !isOnControl) {
      startRename();
    }
  };

  const handleKeyDown = (event: KeyboardEvent<HTMLElement>) => {
    const isPillFocused = event.target === event.currentTarget;
    // a column also renames on F2 from a control inside it, such as its Remove button
    const isRenameKeyTarget = isPillFocused || kind === "column";
    if (canRename && event.key === "F2" && isRenameKeyTarget) {
      event.preventDefault();
      startRename();
    } else if (
      onOpen !== undefined &&
      isPillFocused &&
      (event.key === "Enter" || event.key === " ")
    ) {
      event.preventDefault();
      if (!isSelected) {
        onOpen();
      }
    }
  };

  return {
    pillRef,
    isRenaming,
    description,
    descriptionId,
    dropRename,
    handleRename,
    handleRenameClose,
    handleKeyDown,
    pillProps: {
      "aria-describedby": description !== undefined ? descriptionId : undefined,
      "aria-keyshortcuts": canRename ? "F2" : undefined,
      onClick: canRename ? handleDelayedClick : onOpen,
      onMouseDown: canRename ? handleMouseDown : undefined,
      onDoubleClick: canRename ? handleDoubleClick : undefined,
    },
  };
}
