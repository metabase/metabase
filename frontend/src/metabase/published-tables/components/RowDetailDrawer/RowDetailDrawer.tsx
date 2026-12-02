import { useHotkeys } from "@mantine/hooks";
import cx from "classnames";
import { type PointerEvent, useState } from "react";
import { t } from "ttag";

import { useListTableForeignKeysQuery } from "metabase/api/table";
import { Link } from "metabase/common/components/Link";
import Animation from "metabase/css/core/animation.module.css";
import {
  DetailsGroup,
  Header,
  Relationships,
} from "metabase/detail-view/components";
import {
  getEntityIcon,
  getHeaderColumns,
  getRowName,
} from "metabase/detail-view/utils";
import {
  ActionIcon,
  Box,
  Divider,
  Drawer,
  Group,
  Icon,
  Stack,
  Tooltip,
  rem,
} from "metabase/ui";
import { isPK } from "metabase-lib/v1/types/utils/isa";
import type { DatasetColumn, RowValues, Table } from "metabase-types/api";

import S from "./RowDetailDrawer.module.css";

const DEFAULT_WIDTH = 600;
const MIN_WIDTH = 400;
/** How much of the page stays visible beside the widest drawer. */
const MIN_PAGE_WIDTH = 240;

interface RowDetailDrawerProps {
  table: Table;
  columns: DatasetColumn[];
  row: RowValues;
  onClose: () => void;
  onPreviousClick: (() => void) | undefined;
  onNextClick: (() => void) | undefined;
}

/**
 * One row of a table, in a drawer the user can widen by dragging its left
 * border. The content is laid out like the row drawer of a List model.
 */
export function RowDetailDrawer({
  table,
  columns,
  row,
  onClose,
  onPreviousClick,
  onNextClick,
}: RowDetailDrawerProps) {
  const [width, setWidth] = useState(DEFAULT_WIDTH);
  const [isResizing, setIsResizing] = useState(false);
  const { data: tableForeignKeys } = useListTableForeignKeysQuery(table.id);

  const pkIndex = columns.findIndex((column) => isPK(column));
  const rowId = pkIndex >= 0 ? row[pkIndex] : null;
  const hasRowId = typeof rowId === "string" || typeof rowId === "number";
  const url = hasRowId
    ? `/table/${table.id}/detail/${encodeURIComponent(String(rowId))}`
    : undefined;
  const hasHeader = getHeaderColumns(columns).length > 0;

  useHotkeys([
    ["ArrowUp", () => onPreviousClick?.(), { preventDefault: false }],
    ["ArrowDown", () => onNextClick?.(), { preventDefault: false }],
  ]);

  const handleResizeStart = (event: PointerEvent<HTMLDivElement>) => {
    event.preventDefault();
    event.currentTarget.setPointerCapture(event.pointerId);
    setIsResizing(true);
  };

  const handleResize = (event: PointerEvent<HTMLDivElement>) => {
    if (isResizing) {
      const maxWidth = Math.max(MIN_WIDTH, window.innerWidth - MIN_PAGE_WIDTH);
      const nextWidth = window.innerWidth - event.clientX;
      setWidth(Math.min(maxWidth, Math.max(MIN_WIDTH, nextWidth)));
    }
  };

  return (
    <Drawer.Root
      opened
      position="right"
      size={width}
      padding={0}
      lockScroll={false}
      trapFocus={false}
      data-testid="row-detail-drawer"
      onClose={onClose}
    >
      <Drawer.Content
        classNames={{ content: cx(S.content, Animation.slideLeft) }}
        aria-label={t`Row details`}
        transitionProps={{ duration: 0 }}
        w={width}
      >
        <div
          className={cx(S.resizeHandle, { [S.resizing]: isResizing })}
          role="separator"
          aria-orientation="vertical"
          aria-label={t`Resize`}
          data-testid="row-detail-drawer-resize-handle"
          onPointerDown={handleResizeStart}
          onPointerMove={handleResize}
          onPointerUp={() => setIsResizing(false)}
          onPointerCancel={() => setIsResizing(false)}
        />

        <Drawer.Body className={S.body} p={0} pt="xl">
          <Group gap="lg" justify="flex-end" px="xxl">
            <Tooltip disabled={!onPreviousClick} label={t`Previous row`}>
              <ActionIcon
                aria-label={t`Previous row`}
                disabled={!onPreviousClick}
                size="sm"
                variant="subtle"
                onClick={onPreviousClick}
              >
                <Icon name="chevronup" />
              </ActionIcon>
            </Tooltip>

            <Tooltip disabled={!onNextClick} label={t`Next row`}>
              <ActionIcon
                aria-label={t`Next row`}
                disabled={!onNextClick}
                size="sm"
                variant="subtle"
                onClick={onNextClick}
              >
                <Icon name="chevrondown" />
              </ActionIcon>
            </Tooltip>

            <Divider orientation="vertical" />

            {url && (
              <Tooltip label={t`Open in full page`}>
                <Box>
                  <ActionIcon
                    aria-label={t`Open in full page`}
                    component={Link}
                    size="sm"
                    variant="subtle"
                    to={url}
                  >
                    <Icon name="expand" />
                  </ActionIcon>
                </Box>
              </Tooltip>
            )}

            <Tooltip label={t`Close`}>
              <ActionIcon
                aria-label={t`Close`}
                size="sm"
                variant="subtle"
                onClick={onClose}
              >
                <Icon name="close" />
              </ActionIcon>
            </Tooltip>
          </Group>

          <Stack className={S.scrollable} gap={0} h="100%">
            <Stack gap={0} mih="100%">
              {hasHeader && (
                <Box pb="lg" pt="xxs" px={rem(56)}>
                  <Box
                    // misaligned on purpose, as in the model drawer: the round avatar looks aligned this way
                    ml={rem(-8)}
                  >
                    <Header
                      columns={columns}
                      icon={getEntityIcon(table.entity_type)}
                      row={row}
                    />
                  </Box>
                </Box>
              )}

              <Group pb={rem(48)} pt="xxl" px={rem(56)}>
                <Stack gap={rem(64)} h="100%" maw={rem(900)} w="100%">
                  <DetailsGroup columns={columns} row={row} />
                </Stack>
              </Group>

              {hasRowId && tableForeignKeys && tableForeignKeys.length > 0 && (
                <Box
                  flex="1"
                  bg="background_page-secondary"
                  px={rem(56)}
                  py={rem(48)}
                >
                  <Relationships
                    rowId={rowId}
                    rowName={getRowName(columns, row) || rowId}
                    tableForeignKeys={tableForeignKeys}
                    onClick={onClose}
                  />
                </Box>
              )}
            </Stack>
          </Stack>
        </Drawer.Body>
      </Drawer.Content>
    </Drawer.Root>
  );
}
