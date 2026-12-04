import { t } from "ttag";

import { FormTextInput } from "metabase/forms";

export function UrlInput() {
  return (
    <FormTextInput
      name="url"
      label={t`Repository URL`}
      placeholder="https://git-host.example.com/yourcompany/repo.git"
    />
  );
}
