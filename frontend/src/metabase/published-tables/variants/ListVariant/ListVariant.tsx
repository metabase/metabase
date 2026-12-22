import cx from "classnames";
import { type ReactNode, useMemo, useState } from "react";
import { msgid, ngettext, t } from "ttag";

import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { useDebouncedValue } from "metabase/common/hooks/use-debounced-value";
import {
  ActionIcon,
  Box,
  Center,
  Flex,
  Icon,
  Loader,
  Select,
  Skeleton,
  Stack,
  Text,
  TextInput,
} from "metabase/ui";
import { formatNumber } from "metabase/utils/formatting/numbers";
import { ListView } from "metabase/visualizations/visualizations/List/components/ListView";
import type { DatasetColumn, SegmentId, Table } from "metabase-types/api";

import { PublishedTableAbout } from "../../components/PublishedTableAbout/PublishedTableAbout";
import { PublishedTableHeader } from "../../components/PublishedTableHeader/PublishedTableHeader";
import { RowDetailDrawer } from "../../components/RowDetailDrawer/RowDetailDrawer";
import { TabContent } from "../../components/TabContent/TabContent";
import {
  ROW_LIMIT,
  type RowSort,
  usePublishedTableRows,
} from "../../hooks/use-published-table-rows";
import type { VariantProps } from "../../pages/PublishedTablePage/PublishedTablePage";

import S from "./ListVariant.module.css";

const SEARCH_DEBOUNCE_MS = 300;
/** Limits of the title column's width, in characters. */
const MIN_TITLE_CH = 8;
const MAX_TITLE_CH = 40;
/** The width of each column when the list shows all of them. */
const WIDE_COLUMN_WIDTH = "180px";
/** The height of a row of the refined table, in pixels. */
const REFINED_ROW_HEIGHT = 44;
/** The height of a row of the List visualization, in pixels. */
const LIST_ROW_HEIGHT = 64;

// The loading skeleton: enough rows to fill a tall card, and bar lengths, in
// percent of the column, that repeat without looking regular.
const SKELETON_ROWS = 20;
const SKELETON_HEADER_HEIGHT = 40;
const SKELETON_COLUMNS = 4;
const SKELETON_WIDE_COLUMNS = 8;
const SKELETON_WIDTHS = [72, 48, 85, 60, 38, 66];

/** The value of the segment picker when no segment is chosen. */
const ALL_RECORDS = "all";

interface TableListCardProps {
  table: Table;
  /** Adds a segment picker beside the search box, when the table has segments. */
  withSegmentPicker?: boolean;
  /** Lists every column of the table, and scrolls sideways to fit them. */
  showAllColumns?: boolean;
  /** Draws the list as a compact data table. */
  isRefined?: boolean;
  /** Column headings as pills instead of the refined table's grey band. */
  withPillHeaders?: boolean;
  /** Shown against the right edge of the card, as one surface with it. */
  sidePanel?: ReactNode;
}

/** Same structure as the metric page: header, one big card, About sidebar. */
export function ListVariant({ table, tab }: VariantProps) {
  return (
    <PageContainer data-testid="published-table-page" gap="xxl" pb="0.5rem">
      <PublishedTableHeader table={table} tab={tab} />
      <Flex flex={1} gap="lg" mih={480}>
        {tab === "overview" ? (
          <TableListCard
            table={table}
            sidePanel={<PublishedTableAbout table={table} />}
          />
        ) : (
          <TabContent table={table} tab={tab} />
        )}
      </Flex>
    </PageContainer>
  );
}

export function TableListCard({
  table,
  withSegmentPicker = false,
  showAllColumns = false,
  isRefined = false,
  withPillHeaders = false,
  sidePanel,
}: TableListCardProps) {
  const [searchText, setSearchText] = useState("");
  const [sort, setSort] = useState<RowSort | null>(null);
  const [segmentId, setSegmentId] = useState<SegmentId | null>(null);
  const [openRowIndex, setOpenRowIndex] = useState<number | null>(null);
  const debouncedSearchText = useDebouncedValue(searchText, SEARCH_DEBOUNCE_MS);
  const isSearching = debouncedSearchText.trim().length > 0;

  const segments = (table.segments ?? []).filter(
    (segment) => !segment.archived,
  );
  const hasSegmentPicker = withSegmentPicker && segments.length > 0;
  const hasHeaderBand = isRefined && !withPillHeaders;

  const { data, settings, isFetching, canMatch, error } = usePublishedTableRows(
    table,
    debouncedSearchText,
    sort,
    { segmentId, showAllColumns, showIcon: !isRefined },
  );

  const isPending = isFetching || searchText !== debouncedSearchText;
  const rowCount = canMatch ? (data?.rows.length ?? 0) : 0;
  const openRow = openRowIndex != null ? data?.rows[openRowIndex] : undefined;

  // The title column is as wide as its longest value. Every row is a grid of
  // its own, so the width is worked out here, once for all of them.
  const titleColumnName = settings["list.columns"]?.left[0];
  const titleWidth = useMemo(() => {
    const index =
      data?.cols.findIndex((column) => column.name === titleColumnName) ?? -1;
    if (data == null || index < 0) {
      return undefined;
    }
    const longest = data.rows.reduce(
      (longest, row) => Math.max(longest, String(row[index] ?? "").length),
      data.cols[index].display_name.length,
    );
    // Bold text is wider than the "0" a ch is measured by, hence the extra room.
    const widthInCh = Math.ceil(longest * 1.15) + 1;
    return `${Math.min(Math.max(widthInCh, MIN_TITLE_CH), MAX_TITLE_CH)}ch`;
  }, [data, titleColumnName]);

  // A row index means another row once the rows change, so the drawer closes.
  const handleSearchChange = (searchText: string) => {
    setSearchText(searchText);
    setOpenRowIndex(null);
  };

  const handleSegmentChange = (value: string | null) => {
    setSegmentId(value == null || value === ALL_RECORDS ? null : Number(value));
    setOpenRowIndex(null);
  };

  // Click a column: ascending, then descending, then back to the table's order.
  const handleSortClick = (column: DatasetColumn) => {
    setOpenRowIndex(null);
    setSort((sort) => {
      if (sort?.columnName !== column.name) {
        return { columnName: column.name, direction: "asc" };
      }
      return sort.direction === "asc"
        ? { columnName: column.name, direction: "desc" }
        : null;
    });
  };

  return (
    <Stack flex={1} miw={0} gap="sm">
      <Flex flex={1} mih={0}>
        <Box
          className={cx(S.card, { [S.withSidePanel]: Boolean(sidePanel) })}
          flex={1}
          miw={0}
          data-testid="table-list-card"
        >
          {/* A grey header band comes right below the search box, which
              then needs the same space on both sides. */}
          <Flex p="lg" pb={hasHeaderBand ? "lg" : "sm"} gap="sm">
            <TextInput
              flex={1}
              value={searchText}
              onChange={(event) => handleSearchChange(event.target.value)}
              placeholder={t`Search every column of ${table.display_name}`}
              aria-label={t`Search rows`}
              size="md"
              miw={0}
              leftSection={<Icon name="search" />}
              rightSection={
                isPending ? (
                  <Loader size="xs" />
                ) : searchText.length > 0 ? (
                  <ActionIcon
                    aria-label={t`Clear search`}
                    onClick={() => handleSearchChange("")}
                  >
                    <Icon name="close" />
                  </ActionIcon>
                ) : null
              }
            />
            {hasSegmentPicker && (
              <Select
                data={[
                  {
                    value: ALL_RECORDS,
                    label: t`All records`,
                    icon: "segment" as const,
                  },
                  ...segments.map((segment) => ({
                    value: String(segment.id),
                    label: segment.name,
                    icon: "segment" as const,
                  })),
                ]}
                leftSection={<Icon name="segment" />}
                value={segmentId != null ? String(segmentId) : ALL_RECORDS}
                onChange={handleSegmentChange}
                searchable
                allowDeselect={false}
                nothingFoundMessage={t`No segments found`}
                aria-label={t`Segment`}
                size="md"
                w={240}
                data-testid="segment-picker"
              />
            )}
          </Flex>

          <Box
            className={cx(S.list, {
              [S.stale]: isPending && data != null,
              [S.scrollsSideways]: showAllColumns,
            })}
            style={
              titleWidth != null
                ? {
                    "--list-title-width": titleWidth,
                    "--list-right-column-width": showAllColumns
                      ? WIDE_COLUMN_WIDTH
                      : "minmax(0, 1fr)",
                  }
                : undefined
            }
          >
            {error != null ? (
              <ListMessage
                title={t`We couldn't load these rows`}
                message={t`Try again, or open the table with Explore.`}
              />
            ) : data == null && canMatch ? (
              <ListSkeleton
                rowHeight={isRefined ? REFINED_ROW_HEIGHT : LIST_ROW_HEIGHT}
                columnCount={
                  showAllColumns ? SKELETON_WIDE_COLUMNS : SKELETON_COLUMNS
                }
                withIcon={!isRefined}
              />
            ) : rowCount === 0 ? (
              <ListMessage
                title={
                  isSearching ? t`No rows match your search` : t`No rows yet`
                }
                message={
                  isSearching
                    ? t`The search covers every row of the table. Try a shorter or different word.`
                    : t`This table is empty.`
                }
              />
            ) : (
              data != null && (
                <ListView
                  className={cx({
                    [S.wideList]: showAllColumns,
                    [S.refinedList]: isRefined,
                    [S.bandHeader]: hasHeaderBand,
                    [S.pillHeader]: withPillHeaders,
                  })}
                  rowHeight={isRefined ? REFINED_ROW_HEIGHT : undefined}
                  isRefined={isRefined}
                  headerVariant={withPillHeaders ? "pill" : undefined}
                  data={data}
                  settings={settings}
                  sortedColumnName={sort?.columnName}
                  sortingDirection={sort?.direction}
                  onSortClick={handleSortClick}
                  entityType={table.entity_type ?? undefined}
                  isInteractive
                  onZoomRow={setOpenRowIndex}
                />
              )
            )}
          </Box>
        </Box>
        {sidePanel}
      </Flex>

      <Text
        fz="sm"
        c="text-secondary"
        ta="right"
        data-testid="table-list-row-count"
      >
        {getRowCountMessage(rowCount, isSearching)}
      </Text>

      {data != null && openRow != null && openRowIndex != null && (
        <RowDetailDrawer
          table={table}
          columns={data.cols}
          row={openRow}
          onClose={() => setOpenRowIndex(null)}
          onPreviousClick={
            openRowIndex > 0
              ? () => setOpenRowIndex(openRowIndex - 1)
              : undefined
          }
          onNextClick={
            openRowIndex < data.rows.length - 1
              ? () => setOpenRowIndex(openRowIndex + 1)
              : undefined
          }
        />
      )}
    </Stack>
  );
}

function ListMessage({ title, message }: { title: string; message: string }) {
  return (
    <Center h="100%" p="xl">
      <Stack gap="xs" align="center" maw={360} ta="center">
        <Text fw="bold">{title}</Text>
        <Text c="text-secondary">{message}</Text>
      </Stack>
    </Center>
  );
}

interface ListSkeletonProps {
  rowHeight: number;
  /** Columns after the title. */
  columnCount: number;
  withIcon: boolean;
}

/** Stands in for the list while its first rows load, in the list's shape. */
export function ListSkeleton({
  rowHeight,
  columnCount,
  withIcon,
}: ListSkeletonProps) {
  const gridTemplateColumns = `${withIcon ? "32px " : ""}minmax(0, 1.5fr) repeat(${columnCount}, minmax(0, 1fr))`;

  return (
    <Box
      h="100%"
      style={{ overflow: "hidden" }}
      aria-busy
      aria-label={t`Loading rows`}
      data-testid="table-list-skeleton"
    >
      {Array.from({ length: SKELETON_ROWS + 1 }, (_, rowIndex) => {
        const isHeader = rowIndex === 0;
        return (
          <Box
            key={rowIndex}
            h={isHeader ? SKELETON_HEADER_HEIGHT : rowHeight}
            px="1.4rem"
            style={{
              display: "grid",
              gridTemplateColumns,
              gap: "var(--mantine-spacing-lg)",
              alignItems: "center",
              borderBottom: "1px solid var(--mb-color-border-neutral-subtle)",
            }}
          >
            {withIcon &&
              (isHeader ? <span /> : <Skeleton circle h={32} w={32} />)}
            {Array.from({ length: columnCount + 1 }, (_, columnIndex) => (
              <Skeleton
                key={columnIndex}
                h={isHeader ? 8 : 12}
                radius="sm"
                // Bars of different lengths read as text; equal ones as a grid.
                w={`${SKELETON_WIDTHS[(rowIndex + columnIndex * 2) % SKELETON_WIDTHS.length]}%`}
              />
            ))}
          </Box>
        );
      })}
    </Box>
  );
}

function getRowCountMessage(rowCount: number, isSearching: boolean) {
  const count = formatNumber(rowCount);
  if (rowCount >= ROW_LIMIT) {
    return isSearching
      ? t`Showing the first ${count} matching rows`
      : t`Showing the first ${count} rows`;
  }
  return isSearching
    ? ngettext(msgid`${count} matching row`, `${count} matching rows`, rowCount)
    : ngettext(msgid`${count} row`, `${count} rows`, rowCount);
}
