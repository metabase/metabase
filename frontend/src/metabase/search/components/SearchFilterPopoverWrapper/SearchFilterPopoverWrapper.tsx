import type { ReactNode } from "react";
import { t } from "ttag";

import type {
  FilterTypeKeys,
  SearchFilterPropTypes,
} from "metabase/common/search/types";
import type { StackProps } from "metabase/ui";
import {
  Box,
  Button,
  Center,
  FocusTrap,
  Group,
  Loader,
  Stack,
} from "metabase/ui";

import S from "./SearchFilterPopoverWrapper.module.css";

type SearchFilterPopoverWrapperProps<T extends FilterTypeKeys = any> = {
  children: ReactNode;
  onApply: (value: SearchFilterPropTypes[T]) => void;
  isLoading?: boolean;
} & StackProps;

export const SearchFilterApplyButton = ({
  onApply,
}: Pick<SearchFilterPopoverWrapperProps, "onApply">) => (
  <Button variant="filled" onClick={onApply}>{t`Apply`}</Button>
);

export const SearchFilterPopoverWrapper = ({
  children,
  onApply,
  isLoading = false,
  ...stackProps
}: SearchFilterPopoverWrapperProps) => {
  if (isLoading) {
    return (
      <Center p="xl">
        <Loader />
      </Center>
    );
  }

  return (
    <FocusTrap active>
      {/*
        mih={0} lets the wrapper shrink to the popover's height cap.
        Below the footer's height the footer overflows, and the popover scrolls to it.
      */}
      <Stack w="100%" gap={0} mih={0} {...stackProps}>
        {/*
          A flex column, so content that scrolls by itself,
          like the user picker's list, can shrink to fit.
        */}
        <Stack
          className={S.content}
          gap={0}
          flex="1 1 auto"
          mih={0}
          data-testid="search-filter-content"
        >
          {children}
        </Stack>
        <Box component="hr" className={S.divider} w="100%" flex="none" />
        <Group flex="none" justify="flex-end" align="center" px="sm" pb="sm">
          <SearchFilterApplyButton onApply={onApply} />
        </Group>
      </Stack>
    </FocusTrap>
  );
};
