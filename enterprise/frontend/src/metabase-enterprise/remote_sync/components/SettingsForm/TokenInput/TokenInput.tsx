import { t } from "ttag";

import { FormTextInput } from "metabase/forms";
import { useSetting } from "metabase/settings";

export function TokenInput() {
  const isEnabled = useSetting("remote-sync-enabled");

  return (
    <FormTextInput
      name="token"
      type="password"
      label={t`Access token`}
      description={t`Required for private repositories, and for git-backed version control, which needs write access.`}
      // PROTOTYPE: the saved token never comes back to the browser, so once
      // a repository is connected, bullets in the placeholder stand in for
      // it. They aren't a value: leaving the field empty keeps the token.
      placeholder={isEnabled ? "••••••••••••••••••••" : undefined}
    />
  );
}
