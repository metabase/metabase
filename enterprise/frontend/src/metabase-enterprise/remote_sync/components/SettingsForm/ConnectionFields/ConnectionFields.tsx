import { useFormikContext } from "formik";
import { t } from "ttag";

import { getErrorMessage } from "metabase/api/utils";
import { useToast } from "metabase/common/hooks";
import { FormTextInput } from "metabase/forms";
import { Button, Group } from "metabase/ui";
import { useTestRemoteSyncConnectionMutation } from "metabase-enterprise/api";

import type { SettingsFormValues } from "../../../types";
import { getConnectionRequest } from "../utils";

export function ConnectionFields() {
  return (
    <>
      <FormTextInput
        name="url"
        label={t`Repository URL`}
        placeholder="https://git-host.example.com/yourcompany/repo.git"
      />
      <FormTextInput
        name="token"
        type="password"
        label={t`Access token`}
        description={t`Required for private repositories, and for git-backed version control, which needs write access.`}
      />
      <TestConnectionButton />
    </>
  );
}

function TestConnectionButton() {
  const { values } = useFormikContext<SettingsFormValues>();
  const [testConnection, { isLoading }] = useTestRemoteSyncConnectionMutation();
  const [sendToast] = useToast();

  const handleClick = async () => {
    try {
      await testConnection(getConnectionRequest(values)).unwrap();
      sendToast({ message: t`Connected to the repository`, icon: "check" });
    } catch (error) {
      sendToast({
        message: getErrorMessage(error, t`Couldn't connect to the repository`),
        variant: "negative",
      });
    }
  };

  return (
    <Group>
      <Button
        loading={isLoading}
        disabled={values.url.length === 0}
        onClick={handleClick}
      >{t`Test connection`}</Button>
    </Group>
  );
}
