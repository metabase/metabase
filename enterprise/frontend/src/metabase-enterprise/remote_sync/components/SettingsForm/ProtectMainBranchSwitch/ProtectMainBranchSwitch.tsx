import { useField } from "formik";
import { useId } from "react";
import { t } from "ttag";

import { FormSwitch } from "metabase/forms";
import { Input } from "metabase/ui";

export function ProtectMainBranchSwitch() {
  const id = useId();
  const [{ value: isProtected }] = useField<boolean>("protectMainBranch");

  return (
    <Input.Wrapper
      id={id}
      label={t`Protect the main branch`}
      description={t`Changes are made on separate branches in their own worktrees, and only reach the main branch through a reviewed pull request.`}
    >
      <FormSwitch
        id={id}
        name="protectMainBranch"
        label={isProtected ? t`Enabled` : t`Disabled`}
      />
    </Input.Wrapper>
  );
}
