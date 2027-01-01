import { useCallback, useId } from "react";
import { t } from "ttag";

import { useToast } from "metabase/common/hooks";
import { useSearchParams } from "metabase/router";
import { Box, Flex, Group, Icon, Title } from "metabase/ui";

import type { BookmarkListItem } from "../types";
import { useMockBookmarks } from "../use-mock-bookmarks";
import { getMockScenario } from "../utils";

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

  return (
    <Flex
      className={S.page}
      direction="column"
      wrap="nowrap"
      flex={1}
      pt="lg"
      aria-labelledby={titleId}
    >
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
      <Box className={S.main} flex={1}>
        <Box maw={PAGE_MAX_WIDTH} mx="auto" mb="xl">
          {hasNoBookmarks ? (
            <BookmarksEmptyState />
          ) : (
            <BookmarksList
              bookmarks={bookmarks}
              isLoading={isLoading}
              error={error}
              onRemove={handleRemove}
            />
          )}
        </Box>
      </Box>
    </Flex>
  );
}
