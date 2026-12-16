import { t } from "ttag";

import { Icon, Input, TextInput, type TextInputProps } from "metabase/ui";

import type { BookmarkedItemModel } from "../types";

import { BookmarkTypeFilter } from "./BookmarkTypeFilter";

interface BookmarksControlsProps {
  searchQuery: string;
  modelFilter: BookmarkedItemModel | null;
  /** The size and placeholder of the search input, which differ between the two versions of the page. */
  searchInputProps: Pick<TextInputProps, "flex" | "w" | "placeholder">;
  onSearchQueryChange: (searchQuery: string) => void;
  onModelFilterChange: (modelFilter: BookmarkedItemModel | null) => void;
}

/** The search input and the type filter of the bookmarks list, without a wrapper. */
export function BookmarksControls({
  searchQuery,
  modelFilter,
  searchInputProps,
  onSearchQueryChange,
  onModelFilterChange,
}: BookmarksControlsProps) {
  return (
    <>
      <TextInput
        {...searchInputProps}
        value={searchQuery}
        onChange={(event) => onSearchQueryChange(event.target.value)}
        aria-label={t`Search bookmarks`}
        leftSection={<Icon name="search" aria-hidden />}
        rightSection={
          searchQuery.length > 0 && (
            <Input.ClearButton
              aria-label={t`Clear search`}
              c="text-secondary"
              onClick={() => onSearchQueryChange("")}
            />
          )
        }
      />
      <BookmarkTypeFilter value={modelFilter} onChange={onModelFilterChange} />
    </>
  );
}
