import { t } from "ttag";

import type { SearchFilterComponent } from "metabase/common/search/types";

export const CuratedFilter: SearchFilterComponent<"curated"> = {
  label: () => t`Curated content only`,
  type: "toggle",
  fromUrl: (value) => value === "true",
  toUrl: (value: boolean) => (value ? "true" : null),
};
