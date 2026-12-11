import { useState } from "react";
import { t } from "ttag";

import { getErrorMessage } from "metabase/api/utils";
import { useToast } from "metabase/common/hooks";
import { Button } from "metabase/ui";
import { useImportChangesMutation } from "metabase-enterprise/api";
import type { RemoteSyncTaskId } from "metabase-types/api";

import { trackPullChanges } from "../../../analytics";
import { SyncTaskModal } from "../../SyncTaskModal";

export function PullChangesButton() {
  const [importChanges, { isLoading }] = useImportChangesMutation();
  const [taskId, setTaskId] = useState<RemoteSyncTaskId | null>(null);
  const [sendToast] = useToast();

  const handleClick = async () => {
    try {
      const { task_id } = await importChanges({ force: true }).unwrap();
      trackPullChanges({ triggeredFrom: "admin-settings", force: true });
      if (task_id != null) {
        setTaskId(task_id);
      }
    } catch (error) {
      sendToast({
        message: getErrorMessage(error, t`Couldn't pull changes`),
        variant: "negative",
      });
    }
  };

  return (
    <>
      <Button flex="none" loading={isLoading} onClick={handleClick}>
        {t`Pull changes now`}
      </Button>
      {taskId != null && (
        <SyncTaskModal
          title={t`Pulling changes`}
          taskId={taskId}
          onClose={() => setTaskId(null)}
        />
      )}
    </>
  );
}
