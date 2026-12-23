import { VisualState, useKBar } from "kbar";
import { t } from "ttag";

import { useIsSmallScreen } from "metabase/common/hooks/use-is-small-screen";
import { getSearchTextFromLocation } from "metabase/common/search";
import { useLocation } from "metabase/router";
import { ActionIcon, Button, type ButtonProps, Flex, Icon } from "metabase/ui";
import { METAKEY } from "metabase/utils/browser";

import S from "./SearchButton.module.css";

type SearchButtonProps = {
  mr?: ButtonProps["mr"];
};

export function SearchButton({ mr }: SearchButtonProps) {
  const location = useLocation();
  const { query } = useKBar();
  const isSmallScreen = useIsSmallScreen();
  const searchText = getSearchTextFromLocation(location);

  const handleClick = () => query.setVisualState(VisualState.showing);

  if (isSmallScreen) {
    return (
      <ActionIcon
        variant="subtle"
        size="sm"
        aria-label={t`Search`}
        onClick={handleClick}
      >
        <Icon name="search" />
      </ActionIcon>
    );
  }

  return (
    <Button
      className={S.searchTextButton}
      w="240px"
      mr={mr}
      c={searchText ? "text-primary" : "text-disabled"}
      leftSection={<Icon name="search" c="text-primary" />}
      styles={{
        inner: {
          width: "100%",
        },
        label: {
          display: "inline-flex",
          justifyContent: "space-between",
          width: "100%",
        },
      }}
      aria-label={t`Search`}
      onClick={handleClick}
    >
      <span>{searchText || t`Search...`}</span>
      <Flex gap="xxs">
        <span className={S.shortcutText}>{METAKEY}</span>
        <span className={S.shortcutText}>{t`K`}</span>
      </Flex>
    </Button>
  );
}
