import { t } from "ttag";

import { FormTextInput } from "metabase/forms";

export function TokenInput() {
  return (
    <FormTextInput
      name="token"
      type="password"
      label={t`Access token`}
      description={t`Required for private repositories, and for git-backed version control, which needs write access.`}
    />
  );
}
