import { useField } from "formik";
import { useId } from "react";
import { t } from "ttag";

import { FormSwitch } from "metabase/forms";
import { Input, Stack } from "metabase/ui";

import { UnpushedChangesAlert } from "../UnpushedChangesAlert";

type ProtectMainBranchSwitchProps = {
  hasUnpushedChanges: boolean;
};

export function ProtectMainBranchSwitch({
  hasUnpushedChanges,
}: ProtectMainBranchSwitchProps) {
  const id = useId();
  const [{ value: isProtected }] = useField<boolean>("protectMainBranch");

  return (
    <Stack gap="md">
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
      {isProtected && hasUnpushedChanges && (
        <UnpushedChangesAlert>
          {t`Once the main branch is protected, they can't be pushed. Push them before you save.`}
        </UnpushedChangesAlert>
      )}
    </Stack>
  );
}
