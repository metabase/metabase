import { t } from "ttag";

import { Button, Icon } from "metabase/ui";
import type { IconName } from "metabase-types/api";

import type { ProductAnalysisCounting } from "../../analyses/types";

import S from "./CountingMenu.module.css";

const getLabel = (counting: ProductAnalysisCounting): string => {
  switch (counting) {
    case "person":
      return t`Count people`;
    case "session":
      return t`Count sessions`;
    case "event":
      return t`Count events`;
  }
};

const COUNTING_ICONS: Record<ProductAnalysisCounting, IconName> = {
  person: "person",
  session: "clock",
  event: "calendar",
};

type CountingMenuProps = {
  value: ProductAnalysisCounting;
};

/** What the analysis counts. It's the only option, so it can't be changed. */
export const CountingMenu = ({ value }: CountingMenuProps) => (
  <Button
    className={S.static}
    component="div"
    variant="default"
    leftSection={<Icon name={COUNTING_ICONS[value]} />}
  >
    {getLabel(value)}
  </Button>
);
