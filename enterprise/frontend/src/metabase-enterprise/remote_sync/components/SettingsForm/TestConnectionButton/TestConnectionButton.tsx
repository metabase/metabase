import { useFormikContext } from "formik";
import { t } from "ttag";

import { getErrorMessage } from "metabase/api/utils";
import { useToast } from "metabase/common/hooks";
import { Button, Group } from "metabase/ui";
import { useTestRemoteSyncConnectionMutation } from "metabase-enterprise/api";

import type { SettingsFormValues } from "../../../types";
import { getConnectionRequest } from "../utils";

export function TestConnectionButton() {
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
