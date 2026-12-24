import { t } from "ttag";

import { useUpdateTransformJobMutation } from "metabase/api";
import { useMetadataToasts } from "metabase/common/hooks";
import type { TransformJobId } from "metabase-types/api";

export function useUpdateJobName(jobId: TransformJobId | undefined) {
  const [updateJob] = useUpdateTransformJobMutation();
  const { sendErrorToast, sendSuccessToast } = useMetadataToasts();

  return async (name: string) => {
    if (jobId === undefined) {
      return;
    }
    const { error } = await updateJob({ id: jobId, name });
    if (error) {
      sendErrorToast(t`Failed to update job name`);
    } else {
      sendSuccessToast(t`Job name updated`);
    }
  };
}
