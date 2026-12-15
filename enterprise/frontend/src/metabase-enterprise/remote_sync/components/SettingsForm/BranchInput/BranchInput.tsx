import { t } from "ttag";

import { FormTextInput } from "metabase/forms";

export function BranchInput() {
  return (
    <FormTextInput
      name="branch"
      label={t`Branch`}
      description={t`Leave empty to use the repository's default branch.`}
    />
  );
}
