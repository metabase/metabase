import { t } from "ttag";

import { FormSwitch } from "metabase/forms";

export function AutoImportSwitch() {
  return <FormSwitch name="autoImport" label={t`Pull changes automatically`} />;
}
