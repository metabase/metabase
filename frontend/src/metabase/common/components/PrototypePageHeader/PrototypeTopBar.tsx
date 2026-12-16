// PROTOTYPE: the bar across the top of a "Roman's version" page in an area without
// the main app bar (Monitor, Data Studio). It holds the app switcher.
import { AppSwitcher } from "metabase/nav/components/AppSwitcher";
import { Flex } from "metabase/ui";

import S from "./PrototypeTopBar.module.css";

const TOP_BAR_HEIGHT = "3.25rem";

export function PrototypeTopBar() {
  return (
    <Flex
      className={S.topBar}
      align="center"
      justify="flex-end"
      flex="0 0 auto"
      h={TOP_BAR_HEIGHT}
      px="lg"
      bg="background_page-secondary"
    >
      <AppSwitcher />
    </Flex>
  );
}
