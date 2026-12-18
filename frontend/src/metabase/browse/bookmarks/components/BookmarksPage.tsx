import cx from "classnames";
import { useCallback, useId, useState } from "react";
import { t } from "ttag";

import { useRomansVersion } from "metabase/common/components/PrototypeBar/use-romans-version";
import {
  PROTOTYPE_PAGE_PADDING_TOP,
  PROTOTYPE_PAGE_PADDING_X,
  PROTOTYPE_SEARCH_WIDTH,
  PrototypePageHeader,
} from "metabase/common/components/PrototypePageHeader";
import { useToast } from "metabase/common/hooks";
import { useSearchParams } from "metabase/router";
import { Box, Flex, Group, Icon, Title } from "metabase/ui";

import type { BookmarkListItem, BookmarkedItemModel } from "../types";
import { useMockBookmarks } from "../use-mock-bookmarks";
import { getMockScenario } from "../utils";

import { BookmarksControls } from "./BookmarksControls";
import { BookmarksEmptyState } from "./BookmarksEmptyState";
import { BookmarksList } from "./BookmarksList";
import S from "./BookmarksPage.module.css";

// Same column width as the browse pages.
const PAGE_MAX_WIDTH = "64rem";

export function BookmarksPage() {
  const [searchParams] = useSearchParams();
  const { bookmarks, isLoading, error, removeBookmark, restoreBookmark } =
    useMockBookmarks(getMockScenario(searchParams.get("mock")));
  const [sendToast] = useToast();
  const titleId = useId();
  const [isRomansVersion] = useRomansVersion();
  const [searchQuery, setSearchQuery] = useState("");
  const [modelFilter, setModelFilter] = useState<BookmarkedItemModel | null>(
    null,
  );

  const handleRemove = useCallback(
    (bookmark: BookmarkListItem) => {
      removeBookmark(bookmark.id);
      sendToast({
        message: t`Bookmark removed`,
        action: () => restoreBookmark(bookmark.id),
      });
    },
    [removeBookmark, restoreBookmark, sendToast],
  );

  const hasNoBookmarks = !isLoading && !error && bookmarks.length === 0;

  const bookmarksContent = hasNoBookmarks ? (
    <BookmarksEmptyState />
  ) : (
    <BookmarksList
      bookmarks={bookmarks}
      isLoading={isLoading}
      error={error}
      searchQuery={searchQuery}
      modelFilter={modelFilter}
      hasControls={!isRomansVersion}
      onSearchQueryChange={setSearchQuery}
      onModelFilterChange={setModelFilter}
      onRemove={handleRemove}
    />
  );

  return (
    <Flex
      className={cx(S.page, { [S.fixedHeight]: isRomansVersion })}
      direction="column"
      wrap="nowrap"
      flex={1}
      pt={isRomansVersion ? 0 : "lg"}
      aria-labelledby={titleId}
    >
      {isRomansVersion ? (
        <Box
          className={S.header}
          px={PROTOTYPE_PAGE_PADDING_X}
          pt={PROTOTYPE_PAGE_PADDING_TOP}
          pb="xxl"
        >
          <PrototypePageHeader title={t`Bookmarks`} titleId={titleId}>
            {!hasNoBookmarks && (
              <BookmarksControls
                searchQuery={searchQuery}
                modelFilter={modelFilter}
                searchInputProps={{
                  w: PROTOTYPE_SEARCH_WIDTH,
                  placeholder: t`Search`,
                }}
                onSearchQueryChange={setSearchQuery}
                onModelFilterChange={setModelFilter}
              />
            )}
          </PrototypePageHeader>
        </Box>
      ) : (
        <Box className={S.header}>
          <Flex maw={PAGE_MAX_WIDTH} mx="auto" h="2.25rem" align="center">
            <Title order={1} id={titleId}>
              <Group gap="sm">
                <Icon name="bookmark" size={24} c="icon-brand" />
                {t`Bookmarks`}
              </Group>
            </Title>
          </Flex>
        </Box>
      )}
      {isRomansVersion ? (
        <Flex
          className={S.main}
          direction="column"
          flex={1}
          mih={0}
          px={PROTOTYPE_PAGE_PADDING_X}
        >
          {/* the 32px bottom padding comes from S.main */}
          <Flex direction="column" flex={1} mih={0}>
            {bookmarksContent}
          </Flex>
        </Flex>
      ) : (
        <Box className={S.main} flex={1}>
          <Box maw={PAGE_MAX_WIDTH} mx="auto" mb="xl">
            {bookmarksContent}
          </Box>
        </Box>
      )}
    </Flex>
  );
}
