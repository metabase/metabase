import { type KeyboardEvent, useRef, useState } from "react";
import { t } from "ttag";

import S from "./ExpressionNameInput.module.css";

type ExpressionNameInputProps = {
  /** The name that the pill shows, for the field's label and placeholder. */
  name: string;
  initialValue: string;
  onRename: (name: string) => void;
  /** `moveFocus` is true for Enter and Escape. A blur leaves the focus where it went. */
  onClose: (moveFocus: boolean) => void;
};

/**
 * Edits a custom column name in place. Enter or leaving the field keeps a changed name,
 * Escape and an empty name keep the old one.
 *
 * Pointer and key events stay inside, so that the draggable pill around it doesn't react.
 */
export function ExpressionNameInput({
  name,
  initialValue,
  onRename,
  onClose,
}: ExpressionNameInputProps) {
  const [value, setValue] = useState(initialValue);
  const isClosedRef = useRef(false);

  const close = (keepChanges: boolean, moveFocus: boolean) => {
    if (isClosedRef.current) {
      return;
    }
    isClosedRef.current = true;
    const nextName = value.trim();
    if (keepChanges && nextName.length > 0 && nextName !== initialValue) {
      onRename(nextName);
    }
    onClose(moveFocus);
  };

  const handleKeyDown = (event: KeyboardEvent<HTMLInputElement>) => {
    event.stopPropagation();
    if (event.nativeEvent.isComposing) {
      return;
    }
    if (event.key === "Enter") {
      event.preventDefault();
      close(true, true);
    } else if (event.key === "Escape") {
      event.preventDefault();
      close(false, true);
    }
  };

  return (
    <input
      className={S.input}
      value={value}
      placeholder={name}
      aria-label={t`Rename ${name}`}
      autoFocus
      spellCheck={false}
      onFocus={(event) => moveCaretToEnd(event.currentTarget)}
      onChange={(event) => setValue(event.currentTarget.value)}
      onKeyDown={handleKeyDown}
      onBlur={() => close(true, false)}
      onMouseDown={(event) => event.stopPropagation()}
      onTouchStart={(event) => event.stopPropagation()}
      onClick={(event) => event.stopPropagation()}
      onDoubleClick={(event) => event.stopPropagation()}
    />
  );
}

function moveCaretToEnd(input: HTMLInputElement) {
  const end = input.value.length;
  input.setSelectionRange(end, end);
}
