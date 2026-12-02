import { t } from "ttag";

import { useConfirmation } from "metabase/common/hooks/use-confirmation";
import { Button } from "metabase/ui";
import { useUpdateRemoteSyncSettingsMutation } from "metabase-enterprise/api";

import { trackRemoteSyncDeactivated } from "../../../analytics";

export function TurnOffButton() {
  const [updateSettings, { isLoading }] = useUpdateRemoteSyncSettingsMutation();
  const { show: showConfirmation, modalContent } = useConfirmation();

  const handleClick = () =>
    showConfirmation({
      title: t`Turn off git integration?`,
      message: t`Content stays on this instance, but it won't sync with the repository any more. Worktrees are deleted with their changes.`,
      confirmButtonText: t`Turn off`,
      onConfirm: async () => {
        await updateSettings({ "remote-sync-url": null }).unwrap();
        trackRemoteSyncDeactivated();
      },
    });

  return (
    <>
      <Button flex="none" loading={isLoading} onClick={handleClick}>
        {t`Turn off git integration`}
      </Button>
      {modalContent}
    </>
  );
}
