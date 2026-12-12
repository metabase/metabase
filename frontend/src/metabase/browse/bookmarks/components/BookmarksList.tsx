import { useMemo, useState } from "react";
import { t } from "ttag";

import { DelayedLoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper/DelayedLoadingAndErrorWrapper";
import {
  Card,
  Flex,
  Icon,
  Input,
  Stack,
  TextInput,
  TreeTableSkeleton,
} from "metabase/ui";

import type { BookmarkListItem, BookmarkedItemModel } from "../types";
import { getBookmarkedItemModel } from "../utils";

import { BookmarkTypeFilter } from "./BookmarkTypeFilter";
import { BookmarksTable } from "./BookmarksTable";

const SKELETON_COLUMN_WIDTHS = [0.3, 0.12, 0.2, 0.17, 0.16, 0.05];
// The height of the skeleton, so the card doesn't jump before it appears.
const LOADING_MIN_HEIGHT = "25rem";

interface BookmarksListProps {
  bookmarks: BookmarkListItem[];
  isLoading: boolean;
  error: unknown;
  onRemove: (bookmark: BookmarkListItem) => void;
}

export function BookmarksList({
  bookmarks,
  isLoading,
  error,
  onRemove,
}: BookmarksListProps) {
  const [searchQuery, setSearchQuery] = useState("");
  const [modelFilter, setModelFilter] = useState<BookmarkedItemModel | null>(
    null,
  );

  const bookmarksOfSelectedType = useMemo(
    () =>
      modelFilter === null
        ? bookmarks
        : bookmarks.filter(
            (bookmark) => getBookmarkedItemModel(bookmark) === modelFilter,
          ),
    [bookmarks, modelFilter],
  );

  return (
    <Stack gap="lg">
      <Flex gap="lg">
        <TextInput
          flex={1}
          value={searchQuery}
          onChange={(event) => setSearchQuery(event.target.value)}
          placeholder={t`Search by name or collection…`}
          aria-label={t`Search bookmarks`}
          leftSection={<Icon name="search" aria-hidden />}
          rightSection={
            searchQuery.length > 0 && (
              <Input.ClearButton
                aria-label={t`Clear search`}
                c="text-secondary"
                onClick={() => setSearchQuery("")}
              />
            )
          }
        />
        <BookmarkTypeFilter value={modelFilter} onChange={setModelFilter} />
      </Flex>
      <Card withBorder p={0}>
        {isLoading || error ? (
          <Flex direction="column" justify="center" mih={LOADING_MIN_HEIGHT}>
            <DelayedLoadingAndErrorWrapper
              loading={isLoading}
              error={error}
              loader={
                <TreeTableSkeleton columnWidths={SKELETON_COLUMN_WIDTHS} />
              }
            />
          </Flex>
        ) : (
          <BookmarksTable
            bookmarks={bookmarksOfSelectedType}
            searchQuery={searchQuery}
            onRemove={onRemove}
          />
        )}
      </Card>
    </Stack>
  );
}
