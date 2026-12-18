import { useMemo } from "react";
import { t } from "ttag";

import { DelayedLoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper/DelayedLoadingAndErrorWrapper";
import { useRomansVersion } from "metabase/common/components/PrototypeBar/use-romans-version";
import { useTableCardProps } from "metabase/common/components/PrototypeBar/use-table-card-props";
import { PrototypeSkeletonCrossfade } from "metabase/common/components/PrototypeSkeletonCrossfade";
import { Card, Flex, Stack, TreeTableSkeleton } from "metabase/ui";

import type { BookmarkListItem, BookmarkedItemModel } from "../types";
import { getBookmarkedItemModel } from "../utils";

import { BookmarksControls } from "./BookmarksControls";
import { BookmarksTable } from "./BookmarksTable";

const SKELETON_COLUMN_WIDTHS = [0.3, 0.12, 0.2, 0.17, 0.16, 0.05];
// The height of the skeleton, so the card doesn't jump before it appears.
const LOADING_MIN_HEIGHT = "25rem";

interface BookmarksListProps {
  bookmarks: BookmarkListItem[];
  isLoading: boolean;
  error: unknown;
  searchQuery: string;
  modelFilter: BookmarkedItemModel | null;
  /** False when the page header shows the search input and filter instead. */
  hasControls: boolean;
  onSearchQueryChange: (searchQuery: string) => void;
  onModelFilterChange: (modelFilter: BookmarkedItemModel | null) => void;
  onRemove: (bookmark: BookmarkListItem) => void;
}

export function BookmarksList({
  bookmarks,
  isLoading,
  error,
  searchQuery,
  modelFilter,
  hasControls,
  onSearchQueryChange,
  onModelFilterChange,
  onRemove,
}: BookmarksListProps) {
  const [isRomansVersion] = useRomansVersion();
  const tableCardProps = useTableCardProps();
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
    // Roman's version: the list is as tall as the page allows, and the rows scroll in the card
    <Stack gap="lg" {...(isRomansVersion ? { flex: 1, mih: 0 } : {})}>
      {hasControls && (
        <Flex gap="lg">
          <BookmarksControls
            searchQuery={searchQuery}
            modelFilter={modelFilter}
            searchInputProps={{
              flex: 1,
              placeholder: t`Search by name or collection…`,
            }}
            onSearchQueryChange={onSearchQueryChange}
            onModelFilterChange={onModelFilterChange}
          />
        </Flex>
      )}
      <Card {...tableCardProps} p={0}>
        {isRomansVersion && !error ? (
          <PrototypeSkeletonCrossfade
            isLoading={isLoading}
            skeleton={
              <TreeTableSkeleton
                columnWidths={SKELETON_COLUMN_WIDTHS}
                variant="spacious"
              />
            }
          >
            <BookmarksTable
              bookmarks={bookmarksOfSelectedType}
              searchQuery={searchQuery}
              onRemove={onRemove}
            />
          </PrototypeSkeletonCrossfade>
        ) : isLoading || error ? (
          <Flex direction="column" justify="center" mih={LOADING_MIN_HEIGHT}>
            <DelayedLoadingAndErrorWrapper
              loading={isLoading}
              error={error}
              loader={
                <TreeTableSkeleton
                  columnWidths={SKELETON_COLUMN_WIDTHS}
                  variant={isRomansVersion ? "spacious" : "default"}
                />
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
