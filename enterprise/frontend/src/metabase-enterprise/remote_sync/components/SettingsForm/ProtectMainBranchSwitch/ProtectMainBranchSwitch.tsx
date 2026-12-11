import { useField } from "formik";
import { useId } from "react";
import { t } from "ttag";

import { FormSwitch } from "metabase/forms";
import { Input } from "metabase/ui";

type ProtectMainBranchSwitchProps = {
  hasUnpushedChanges: boolean;
};

export function ProtectMainBranchSwitch({
  hasUnpushedChanges,
}: ProtectMainBranchSwitchProps) {
  const id = useId();
  const [{ value: isProtected }] = useField<boolean>("protectMainBranch");
  const isDisabled = hasUnpushedChanges && !isProtected;

  return (
    <Input.Wrapper
      id={id}
      label={t`Protect the main branch`}
      description={
        isDisabled
          ? t`Push your changes first: protecting the main branch discards changes that aren't pushed yet.`
          : t`Changes are made on separate branches in their own worktrees, and only reach the main branch through a reviewed pull request.`
      }
    >
      <FormSwitch
        id={id}
        name="protectMainBranch"
        label={isProtected ? t`Enabled` : t`Disabled`}
        disabled={isDisabled}
      />
    </Input.Wrapper>
  );
}
