import type { KeyboardEvent, MouseEvent as ReactMouseEvent } from "react";

import S from "../DevToolbar.module.css";

const RESIZE_STEP = 20;

type Props = {
  panelId: string;
  height: number;
  minHeight: number;
  maxHeight: number;
  onResize: (height: number) => void;
  onMouseDown: (event: ReactMouseEvent) => void;
};

export const ResizeHandle = ({
  panelId,
  height,
  minHeight,
  maxHeight,
  onResize,
  onMouseDown,
}: Props) => {
  const handleKeyDown = (event: KeyboardEvent) => {
    const heightByKey: Partial<Record<string, number>> = {
      ArrowUp: height + RESIZE_STEP,
      ArrowDown: height - RESIZE_STEP,
      Home: minHeight,
      End: maxHeight,
    };
    const nextHeight = heightByKey[event.key];
    if (typeof nextHeight === "number") {
      event.preventDefault();
      onResize(nextHeight);
    }
  };

  return (
    <div
      className={S.ResizeHandle}
      role="separator"
      tabIndex={0}
      aria-orientation="horizontal"
      aria-label="Resize diagnostics panel"
      aria-controls={panelId}
      aria-valuenow={height}
      aria-valuemin={minHeight}
      aria-valuemax={maxHeight}
      onKeyDown={handleKeyDown}
      onMouseDown={onMouseDown}
    />
  );
};
