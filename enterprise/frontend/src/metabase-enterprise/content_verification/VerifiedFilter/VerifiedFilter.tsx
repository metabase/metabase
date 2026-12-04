import { t } from "ttag";

import type { SearchFilterComponent } from "metabase/common/search/types";
import type { RemoteSyncOpts } from "metabase/plugins";

export const VerifiedFilter: SearchFilterComponent<"verified"> = {
  label: () => t`Verified items only`,
  type: "toggle",
  fromUrl: (value) => value === "true",
  toUrl: (value: boolean) => (value ? "true" : null),
};

export function getVerifiedFilter({
  isRemoteSyncEnabled,
}: RemoteSyncOpts): SearchFilterComponent<"verified"> | null {
  return isRemoteSyncEnabled ? null : VerifiedFilter;
}
