import { useField } from "formik";
import { useId } from "react";
import { t } from "ttag";

import { FormSwitch } from "metabase/forms";
import { Input } from "metabase/ui";

export function ProtectMainBranchSwitch() {
  const id = useId();
  const [{ value: branch }] = useField<string>("branch");
  const [{ value: isProtected }] = useField<boolean>("protectMainBranch");
  const branchName = branch.trim();

  return (
    <Input.Wrapper
      id={id}
      label={
        branchName !== ""
          ? t`Protect the ${branchName} branch`
          : t`Protect the main branch`
      }
      description={
        branchName !== ""
          ? t`Changes are made on separate branches in their own worktrees, and only reach the ${branchName} branch through a reviewed pull request.`
          : t`Changes are made on separate branches in their own worktrees, and only reach the main branch through a reviewed pull request.`
      }
    >
      <FormSwitch
        id={id}
        name="protectMainBranch"
        label={isProtected ? t`Enabled` : t`Disabled`}
      />
    </Input.Wrapper>
  );
}
