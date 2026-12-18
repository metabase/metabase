import type { MouseEvent } from "react";
import { useCallback, useMemo } from "react";
import { t } from "ttag";

import { DateTime } from "metabase/common/components/DateTime";
import { Link } from "metabase/common/components/Link";
import { ListEmptyState } from "metabase/common/components/ListEmptyState";
import { useRomansVersion } from "metabase/common/components/PrototypeBar/use-romans-version";
import { modelIconMap } from "metabase/common/utils/icon";
import { getTranslatedEntityName } from "metabase/common/utils/model-names";
import { useNavigate } from "metabase/router";
import type { RenderRowLink, TreeTableColumnDef } from "metabase/ui";
import {
  ActionIcon,
  Ellipsified,
  EntityNameCell,
  Icon,
  Menu,
  TreeTable,
  useTreeTableInstance,
} from "metabase/ui";
import * as Urls from "metabase/urls";
import { EMPTY_CELL_PLACEHOLDER } from "metabase/utils/constants";
import { getUserName } from "metabase/utils/user";

import type { BookmarkListItem } from "../types";
import { getBookmarkedItemModel } from "../utils";

import S from "./BookmarksTable.module.css";

interface BookmarksTableProps {
  bookmarks: BookmarkListItem[];
  searchQuery: string;
  onRemove: (bookmark: BookmarkListItem) => void;
}

const NAME_MIN_WIDTH = 240;
// PROTOTYPE: Roman's version widens the gap after the name by 48px.
const ROMANS_VERSION_NAME_MIN_WIDTH = 288;

const getNodeId = (bookmark: BookmarkListItem) => bookmark.id;

const matchesSearchQuery = (
  row: { original: BookmarkListItem },
  _columnId: string,
  searchQuery: string,
) => {
  const query = searchQuery.trim().toLowerCase();
  const { name, collection } = row.original;
  return (
    name.toLowerCase().includes(query) ||
    collection.name.toLowerCase().includes(query)
  );
};

const renderRowLink: RenderRowLink<BookmarkListItem> = (row, props) => (
  <Link to={Urls.bookmark(row.original)} {...props} />
);

export function BookmarksTable({
  bookmarks,
  searchQuery,
  onRemove,
}: BookmarksTableProps) {
  const navigate = useNavigate();
  const [isRomansVersion] = useRomansVersion();

  const columns = useMemo<TreeTableColumnDef<BookmarkListItem>[]>(
    () => [
      {
        id: "name",
        header: t`Name`,
        minWidth: isRomansVersion
          ? ROMANS_VERSION_NAME_MIN_WIDTH
          : NAME_MIN_WIDTH,
        accessorFn: (bookmark) => bookmark.name,
        cell: ({ row }) => (
          <EntityNameCell
            icon={modelIconMap[getBookmarkedItemModel(row.original)]}
            name={row.original.name}
          />
        ),
      },
      {
        id: "type",
        header: t`Type`,
        width: 120,
        accessorFn: (bookmark) => {
          const model = getBookmarkedItemModel(bookmark);
          return getTranslatedEntityName(model) ?? model;
        },
      },
      {
        id: "collection",
        header: t`Collection`,
        width: 200,
        accessorFn: (bookmark) => bookmark.collection.name,
        cell: ({ row }) => (
          <Ellipsified>{row.original.collection.name}</Ellipsified>
        ),
      },
      {
        id: "last_edited_by",
        header: t`Last edited by`,
        width: 170,
        accessorFn: (bookmark) => getUserName(bookmark["last-edit-info"]),
        cell: ({ row }) => (
          <Ellipsified>
            {getUserName(row.original["last-edit-info"]) ||
              EMPTY_CELL_PLACEHOLDER}
          </Ellipsified>
        ),
      },
      {
        id: "last_edited_at",
        header: t`Last edited at`,
        width: 170,
        accessorFn: (bookmark) => bookmark["last-edit-info"]?.timestamp,
        cell: ({ row }) => {
          const lastEditInfo = row.original["last-edit-info"];
          return lastEditInfo ? (
            <DateTime value={lastEditInfo.timestamp} unit="day" />
          ) : (
            EMPTY_CELL_PLACEHOLDER
          );
        },
      },
      {
        id: "actions",
        header: "",
        width: 56,
        enableSorting: false,
        cell: ({ row }) => (
          <BookmarkActionsMenu bookmark={row.original} onRemove={onRemove} />
        ),
      },
    ],
    [onRemove, isRomansVersion],
  );

  const handleRowActivate = useCallback(
    (row: { original: BookmarkListItem }) => {
      navigate(Urls.bookmark(row.original));
    },
    [navigate],
  );

  const instance = useTreeTableInstance({
    data: bookmarks,
    columns,
    getNodeId,
    globalFilter: searchQuery,
    globalFilterFn: matchesSearchQuery,
    onRowActivate: handleRowActivate,
  });

  return (
    <TreeTable
      instance={instance}
      hierarchical={false}
      ariaLabel={t`Bookmarks`}
      withScrollArea={isRomansVersion}
      headerVariant={isRomansVersion ? "subtle" : "pill"}
      rowVariant={isRomansVersion ? "spacious" : "default"}
      classNames={isRomansVersion ? { row: S.row } : undefined}
      emptyState={<ListEmptyState label={t`No bookmarks found`} />}
      renderRowLink={renderRowLink}
    />
  );
}

interface BookmarkActionsMenuProps {
  bookmark: BookmarkListItem;
  onRemove: (bookmark: BookmarkListItem) => void;
}

function BookmarkActionsMenu({ bookmark, onRemove }: BookmarkActionsMenuProps) {
  // The whole row is a link, so the trigger must not follow it.
  const handleTriggerClick = (event: MouseEvent) => {
    event.preventDefault();
    event.stopPropagation();
  };

  return (
    <Menu position="bottom-end">
      <Menu.Target>
        <ActionIcon
          className={S.rowActions}
          variant="subtle"
          aria-label={t`Bookmark actions`}
          onClick={handleTriggerClick}
        >
          <Icon name="ellipsis" />
        </ActionIcon>
      </Menu.Target>
      <Menu.Dropdown onClick={(event) => event.stopPropagation()}>
        <Menu.Item
          leftSection={<Icon name="bookmark" />}
          onClick={() => onRemove(bookmark)}
        >
          {t`Remove from bookmarks`}
        </Menu.Item>
      </Menu.Dropdown>
    </Menu>
  );
}
