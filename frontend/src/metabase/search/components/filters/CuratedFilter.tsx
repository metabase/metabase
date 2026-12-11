import { t } from "ttag";

import type { SearchFilterComponent } from "metabase/common/search/types";

export const CuratedFilter: SearchFilterComponent<"curated"> = {
  label: () => t`Verified or curated items only`,
  type: "toggle",
  fromUrl: (value) => value === "true",
  toUrl: (value: boolean) => (value ? "true" : null),
};
