import { type KeyboardEvent, useRef, useState } from "react";
import { t } from "ttag";

import S from "./ExpressionNameInput.module.css";

type ExpressionNameInputProps = {
  name: string;
  initialValue: string;
  onRename: (name: string) => void;
  onClose: (moveFocus: boolean) => void;
};

/**
 * Enter or a blur keeps a changed name. Escape and an empty name keep the old one.
 * Only Enter and Escape ask to move the focus. Pointer and key events stay inside,
 * so that the draggable pill around the field doesn't react.
 */
export function ExpressionNameInput({
  name,
  initialValue,
  onRename,
  onClose,
}: ExpressionNameInputProps) {
  const [value, setValue] = useState(initialValue);
  const isClosedRef = useRef(false);

  const close = ({
    keepChanges,
    moveFocus,
  }: {
    keepChanges: boolean;
    moveFocus: boolean;
  }) => {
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
      close({ keepChanges: true, moveFocus: true });
    } else if (event.key === "Escape") {
      event.preventDefault();
      close({ keepChanges: false, moveFocus: true });
    }
  };

  return (
    <input
      className={S.input}
      value={value}
      placeholder={name}
      // sizes the field where `field-sizing` isn't supported, and is ignored elsewhere
      size={Math.max((value || name).length, 1)}
      aria-label={t`Rename ${name}`}
      autoFocus
      spellCheck={false}
      onFocus={(event) => moveCaretToEnd(event.currentTarget)}
      onChange={(event) => setValue(event.currentTarget.value)}
      onKeyDown={handleKeyDown}
      onBlur={() => close({ keepChanges: true, moveFocus: false })}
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
