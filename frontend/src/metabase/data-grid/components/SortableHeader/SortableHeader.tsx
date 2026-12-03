import { useSortable } from "@dnd-kit/sortable";
import { CSS } from "@dnd-kit/utilities";
import { type Header, defaultColumnSizing } from "@tanstack/react-table";
import cx from "classnames";
import type React from "react";
import { type CSSProperties, memo, useCallback, useMemo, useRef } from "react";
import { t } from "ttag";

import { MIN_COLUMN_WIDTH } from "../../constants";

import S from "./SortableHeader.module.css";

// if header is dragged fewer than this number of pixels we consider it a click instead of a drag
const HEADER_DRAG_THRESHOLD = 8;
const KEYBOARD_RESIZE_STEP = 10;

type DragPosition = { x: number; y: number };

export interface SortableHeaderProps<TData, TValue> {
  children: React.ReactNode;
  className?: string;
  isColumnReorderingDisabled?: boolean;
  style?: React.CSSProperties;
  header: Header<TData, TValue>;
  labelId: string;
  resizeColumn: (columnId: string, width: number) => void;
  onClick?: (e: React.MouseEvent<HTMLDivElement>, columnId: string) => void;
}

// Unjustified type cast. FIXME
export const SortableHeader = memo(function SortableHeader<TData, TValue>({
  header,
  labelId,
  className,
  children,
  isColumnReorderingDisabled,
  style: styleProp,
  resizeColumn,
  onClick,
}: SortableHeaderProps<TData, TValue>) {
  const canResize = header.column.columnDef.enableResizing;
  const headerClickTargetSelector =
    header.column.columnDef.meta?.headerClickTargetSelector;

  const id = header.column.id;
  const { attributes, isDragging, listeners, setNodeRef, transform } =
    useSortable({
      id,
      disabled: isColumnReorderingDisabled,
    });

  const dragStartPosition = useRef<DragPosition | null>(null);

  const rootStyle = useMemo<CSSProperties>(() => {
    if (isColumnReorderingDisabled) {
      return styleProp ?? {};
    }
    return {
      position: "relative",
      transform: isDragging ? CSS.Translate.toString(transform) : undefined,
      transition: "width transform 0.2s ease-in-out",
      whiteSpace: "nowrap",
      zIndex: isDragging ? 2 : 0,
      cursor: isDragging ? "grabbing" : "pointer",
      outline: "none",
      ...styleProp,
    };
  }, [isDragging, transform, isColumnReorderingDisabled, styleProp]);

  const nodeAttributes = useMemo(() => {
    if (isColumnReorderingDisabled) {
      return onClick ? { role: "button", tabIndex: 0 } : {};
    }

    return {
      ...listeners,
      ...attributes,
    };
  }, [attributes, isColumnReorderingDisabled, listeners, onClick]);

  const handleDragStart = useCallback((e: React.MouseEvent<HTMLDivElement>) => {
    dragStartPosition.current = { x: e.clientX, y: e.clientY };
  }, []);

  const handleDragEnd = useCallback(
    (e: React.MouseEvent<HTMLDivElement>) => {
      if (dragStartPosition.current) {
        const dx = Math.abs(e.clientX - dragStartPosition.current.x);
        const dy = Math.abs(e.clientY - dragStartPosition.current.y);

        const isClicked = dx + dy < HEADER_DRAG_THRESHOLD;
        const isClickTarget = headerClickTargetSelector
          ? // Unjustified type cast. FIXME
            !!(e.target as HTMLElement).closest(headerClickTargetSelector)
          : true;
        if (isClicked && onClick && isClickTarget) {
          onClick(e, id);
        }

        dragStartPosition.current = null;
      }
    },
    [id, onClick, headerClickTargetSelector],
  );

  const resizeHandler = useCallback(
    (e: React.MouseEvent | React.TouchEvent) => {
      header.getResizeHandler()(e);
      e.stopPropagation();
    },
    [header],
  );

  const rootRef = useRef<HTMLDivElement>(null);
  const setRootRef = useCallback(
    (node: HTMLDivElement | null) => {
      rootRef.current = node;
      setNodeRef(node);
    },
    [setNodeRef],
  );
  const minWidth = Math.max(
    MIN_COLUMN_WIDTH,
    header.column.columnDef.minSize ?? 0,
  );
  const maxWidth =
    header.column.columnDef.maxSize ?? defaultColumnSizing.maxSize;

  return (
    <div
      ref={setRootRef}
      className={cx(S.root, className)}
      style={rootStyle}
      onMouseDown={handleDragStart}
      onMouseUp={handleDragEnd}
      onClick={(event) => {
        if (event.detail === 0 && event.target === event.currentTarget) {
          onClick?.(event, id);
        }
      }}
    >
      <div
        className={S.headerContent}
        id={labelId}
        {...nodeAttributes}
        onKeyDown={(event) => {
          // Space still starts keyboard reordering, while Enter opens the column.
          if (
            onClick &&
            !isDragging &&
            event.key === "Enter" &&
            event.target === event.currentTarget
          ) {
            event.preventDefault();
            if (!event.repeat) {
              rootRef.current?.click();
            }
          } else if (!isColumnReorderingDisabled) {
            listeners?.onKeyDown?.(event);
          }
        }}
      >
        {children}
      </div>
      {canResize ? (
        <div
          data-testid={`resize-handle-${id}`}
          className={S.resizeHandle}
          role="separator"
          tabIndex={0}
          aria-orientation="vertical"
          aria-label={t`Resize ${id}`}
          aria-valuenow={header.column.getSize()}
          aria-valuemin={minWidth}
          aria-valuemax={maxWidth}
          onKeyDown={(event) => {
            if (event.key !== "ArrowLeft" && event.key !== "ArrowRight") {
              return;
            }
            event.preventDefault();
            event.stopPropagation();
            const step =
              event.key === "ArrowRight"
                ? KEYBOARD_RESIZE_STEP
                : -KEYBOARD_RESIZE_STEP;
            const size = header.column.getSize();
            const width = Math.min(maxWidth, Math.max(minWidth, size + step));
            if (width !== size) {
              resizeColumn(id, width);
            }
          }}
          onMouseDown={resizeHandler}
          onTouchStart={resizeHandler}
          onMouseOver={(e) => e.stopPropagation()}
        />
      ) : null}
    </div>
  );
}) as <TData, TValue>(
  props: SortableHeaderProps<TData, TValue>,
) => React.ReactElement;
