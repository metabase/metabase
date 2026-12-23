import { t } from "ttag";

import { Loader } from "metabase/ui";

export function SearchLoadingSpinner() {
  return <Loader size="lg" label={t`Loading…`} />;
}
