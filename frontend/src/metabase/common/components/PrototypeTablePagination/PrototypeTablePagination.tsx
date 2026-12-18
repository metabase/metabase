import { c, t } from "ttag";

import type { PaginationControlsProps } from "metabase/common/components/PaginationControls";
import { Flex, Group, Icon, Text, UnstyledButton } from "metabase/ui";

import S from "./PrototypeTablePagination.module.css";

type PrototypeTablePaginationProps = Pick<
  PaginationControlsProps,
  "page" | "pageSize" | "itemsLength" | "onNextPage" | "onPreviousPage"
> & {
  total: number;
};

/**
 * PROTOTYPE: Roman's version. The footer of a paginated table card: the range of rows shown and
 * the previous and next buttons. Renders nothing when everything fits on one page.
 */
export function PrototypeTablePagination({
  page,
  pageSize,
  itemsLength,
  total,
  onNextPage,
  onPreviousPage,
}: PrototypeTablePaginationProps) {
  if (total <= pageSize) {
    return null;
  }

  const rangeStart = page * pageSize + 1;
  const rangeEnd = Math.min(page * pageSize + itemsLength, total);
  const isPreviousDisabled = page === 0;
  const isNextDisabled = page === Math.ceil(total / pageSize) - 1;

  return (
    <Flex
      className={S.footer}
      align="center"
      justify="flex-end"
      gap="xl"
      px="xl"
      role="navigation"
      aria-label="pagination"
    >
      <Group gap="xxs" wrap="nowrap" fz="sm" lh={1.15}>
        <Text component="span" fz="inherit" lh="inherit" fw={600}>
          {rangeStart} - {rangeEnd}
        </Text>
        <Text component="span" fz="inherit" lh="inherit" c="text-disabled">
          {c(
            "Appears in phrases like '1-10 of 100', referring to a page of results. {0} is the total.",
          ).t`of ${total}`}
        </Text>
      </Group>
      <Flex className={S.buttons}>
        <UnstyledButton
          className={S.button}
          disabled={isPreviousDisabled}
          aria-label={t`Previous page`}
          data-testid="previous-page-btn"
          onClick={onPreviousPage ?? undefined}
        >
          <Icon name="chevronleft" size={12} />
        </UnstyledButton>
        <UnstyledButton
          className={S.button}
          disabled={isNextDisabled}
          aria-label={t`Next page`}
          data-testid="next-page-btn"
          onClick={onNextPage ?? undefined}
        >
          <Icon name="chevronright" size={12} />
        </UnstyledButton>
      </Flex>
    </Flex>
  );
}
