import { useVirtualizer } from "@tanstack/react-virtual";
import cx from "classnames";
import { type CSSProperties, useMemo, useRef } from "react";

import { Icon, SortableHeaderPill, Stack, Text } from "metabase/ui";
import type { ComputedVisualizationSettings } from "metabase/viz-core";
import * as Lib from "metabase-lib";
import type {
  DatasetColumn,
  DatasetData,
  ListViewColumns,
} from "metabase-types/api";

import styles from "./ListView.module.css";
import { ListViewItem } from "./ListViewItem";
import { getEntityIcon, getEntityIconColor } from "./styling";

export interface ListViewProps {
  data: DatasetData;
  settings: ComputedVisualizationSettings;
  sortedColumnName?: string;
  sortingDirection?: "asc" | "desc";
  onSortClick: (column: DatasetColumn) => void;
  entityType?: string;
  isInteractive?: boolean;
  className?: string;
  /** In pixels. Rows are 64px tall when it is left out. */
  rowHeight?: number;
  /** PROTOTYPE: the refined table's look for booleans, IDs and categories. */
  isRefined?: boolean;
  /** PROTOTYPE: column headings as the pills of a TreeTable. */
  headerVariant?: "pill";
  onZoomRow?: (rowIndex: number) => void;
}

export function ListView({
  data,
  settings,
  sortedColumnName,
  sortingDirection,
  onSortClick,
  entityType,
  isInteractive,
  className,
  rowHeight,
  isRefined,
  headerVariant,
  onZoomRow,
}: ListViewProps) {
  const { cols, rows } = data;

  const scrollRef = useRef<HTMLDivElement>(null);
  const virtualizer = useVirtualizer({
    count: rows.length,
    getScrollElement: () => scrollRef.current,
    estimateSize: () => rowHeight ?? 64,
    overscan: 10,
  });
  const virtualRows = virtualizer.getVirtualItems();

  const { titleColumn, imageColumn, rightColumns } = useListColumns(
    cols,
    settings?.["list.columns"],
  );

  // Get the appropriate icon based on entity type
  const entityIcon =
    settings?.["list.entity_icon"] || getEntityIcon(entityType);
  const entityIconColor = getEntityIconColor(
    settings?.["list.entity_icon_color"],
  );
  const entityIconEnabled = settings?.["list.entity_icon_enabled"];
  const useImageColumn = settings?.["list.use_image_column"];

  return (
    <Stack
      data-testid="list-view"
      className={cx(styles.listViewContainer, className)}
      style={{
        "--grid-columns": Math.max(rightColumns.length, 1),
        ...(rowHeight != null && { "--list-row-height": `${rowHeight}px` }),
      }}
    >
      <Stack gap={0} className={styles.listContainer}>
        <div
          data-list-header
          className={cx(styles.listHeader, {
            [styles.withIcon]: !!entityIconEnabled,
          })}
        >
          {/* Entity Type Icon Column Placeholder */}
          {entityIconEnabled && <div style={{ width: 32, flexShrink: 0 }} />}

          {/* Title and Subtitle Column */}
          <div>
            {!!titleColumn && (
              <ColumnHeader
                column={titleColumn}
                sortedColumnName={sortedColumnName}
                sortingDirection={sortingDirection}
                onSortClick={onSortClick}
                variant={headerVariant}
                isRefined={isRefined}
              />
            )}
          </div>

          {/* Right Columns */}
          {rightColumns.map((col, colIndex) => (
            <div key={colIndex}>
              <ColumnHeader
                column={col}
                sortedColumnName={sortedColumnName}
                sortingDirection={sortingDirection}
                onSortClick={onSortClick}
                variant={headerVariant}
                isRefined={isRefined}
                style={{
                  flexShrink: 0,
                }}
              />
            </div>
          ))}
        </div>

        <div
          style={{
            height: "100%",
            overflowY: "auto",
          }}
          ref={scrollRef}
        >
          <div
            style={{
              height: virtualizer.getTotalSize(),
              position: "relative",
            }}
          >
            <Stack className={styles.listBody}>
              {virtualRows.map(({ key, index, start }) => {
                const row = rows[index];
                return (
                  <ListViewItem
                    key={key}
                    row={row}
                    rows={rows}
                    cols={cols}
                    settings={settings}
                    entityIcon={entityIconEnabled ? entityIcon : undefined}
                    entityIconColor={entityIconColor}
                    imageColumn={
                      entityIconEnabled && useImageColumn
                        ? imageColumn
                        : undefined
                    }
                    titleColumn={titleColumn}
                    rightColumns={rightColumns}
                    isRefined={isRefined}
                    onClick={() => isInteractive && onZoomRow?.(index)}
                    className={styles.listItemVirtualized}
                    style={{
                      transform: `translateY(${start}px)`,
                      cursor: isInteractive ? "pointer" : "default",
                    }}
                  />
                );
              })}
            </Stack>
          </div>
        </div>
      </Stack>
    </Stack>
  );
}

interface ColumnHeaderProps {
  column: DatasetColumn;
  sortedColumnName?: string;
  sortingDirection?: "asc" | "desc";
  onSortClick: (column: DatasetColumn) => void;
  style?: CSSProperties;
  variant?: "pill";
  /** PROTOTYPE: marks the sorted column with a small chevron. */
  isRefined?: boolean;
}

function ColumnHeader({
  column,
  sortedColumnName,
  sortingDirection,
  style,
  variant,
  isRefined,
  onSortClick,
}: ColumnHeaderProps) {
  const isSorted = sortedColumnName === column.name;

  if (variant === "pill") {
    return (
      <SortableHeaderPill
        name={column.display_name}
        sort={isSorted ? sortingDirection : undefined}
        role="button"
        tabIndex={0}
        style={{ width: "fit-content", maxWidth: "100%" }}
        onClick={() => onSortClick(column)}
        onKeyDown={(event) => {
          if (event.key === "Enter" || event.key === " ") {
            event.preventDefault();
            onSortClick(column);
          }
        }}
      />
    );
  }

  return (
    <button
      onClick={() => onSortClick(column)}
      style={{
        ...style,
        cursor: "pointer",
        textAlign: "left",
        display: "flex",
        alignItems: "center",
      }}
    >
      <Text fz="0.875rem" c="text-secondary" style={{ display: "inline" }}>
        {column.display_name}
      </Text>
      {isSorted &&
        (isRefined ? (
          <Icon
            name={sortingDirection === "asc" ? "chevronup" : "chevrondown"}
            c="text-secondary"
            // the size of the chevrons beside the side nav's section headings
            size={8}
            style={{ display: "inline", marginLeft: 4 }}
          />
        ) : (
          <Icon
            name={sortingDirection === "asc" ? "arrow_up" : "arrow_down"}
            c="text-secondary"
            size={14}
            style={{ display: "inline", marginLeft: 4 }}
          />
        ))}
    </button>
  );
}

export function useListColumns(
  cols: DatasetColumn[],
  listSettings?: ListViewColumns,
) {
  // Column role is based on it's position in the list:
  // - First column is title
  // - Next 0-5 columns are right columns
  const titleColumn = useMemo(() => {
    return !listSettings
      ? null
      : cols.find((col) => listSettings?.left[0] === col.name);
  }, [cols, listSettings]);

  const imageColumn = useMemo(() => {
    return cols.find(
      (col) =>
        Lib.isAvatarURL(Lib.legacyColumnTypeInfo(col)) ||
        Lib.isImageURL(Lib.legacyColumnTypeInfo(col)),
    );
  }, [cols]);

  const rightColumns = useMemo(() => {
    return !listSettings
      ? []
      : // Unjustified type cast. FIXME
        (listSettings.right
          .map((colName) => cols.find((col) => col.name === colName))
          .filter(Boolean) as DatasetColumn[]);
  }, [cols, listSettings]);

  return {
    titleColumn,
    imageColumn,
    rightColumns,
  };
}
