import { useState } from "react";
import { t } from "ttag";

import { useInvalidateHttpActionCacheMutation } from "metabase/api";
import { getErrorMessage } from "metabase/api/utils";
import { ConfirmModal } from "metabase/common/components/ConfirmModal";
import { getFormattedTime } from "metabase/common/components/DateTime";
import { useMetadataToasts } from "metabase/common/hooks";
import { Button, Text } from "metabase/ui";
import type { WritebackActionId } from "metabase-types/api";

type HttpActionCacheClearButtonProps = {
  actionId: WritebackActionId;
  /** When the cache was last cleared; null or undefined when it never was. */
  invalidatedAt: string | null | undefined;
};

/**
 * Clears the result cache of a saved action on every server, after a confirmation, and says when it was last cleared.
 * The cache is runtime state, not the action's definition, so it can be cleared where the definition is read-only.
 */
export function HttpActionCacheClearButton({
  actionId,
  invalidatedAt,
}: HttpActionCacheClearButtonProps) {
  const [isConfirming, setIsConfirming] = useState(false);
  const [errorMessage, setErrorMessage] = useState<string>();
  const [invalidateCache] = useInvalidateHttpActionCacheMutation();
  const { sendSuccessToast } = useMetadataToasts();

  const handleConfirm = async () => {
    try {
      await invalidateCache({ id: actionId }).unwrap();
      sendSuccessToast(t`Cache cleared`);
      setIsConfirming(false);
    } catch (error) {
      setErrorMessage(getErrorMessage(error));
    }
  };

  const handleClose = () => {
    setIsConfirming(false);
    setErrorMessage(undefined);
  };

  return (
    <>
      <Button onClick={() => setIsConfirming(true)}>{t`Clear cache`}</Button>
      {invalidatedAt !== null && invalidatedAt !== undefined && (
        <Text c="text-secondary">
          {t`Last cleared ${getFormattedTime(invalidatedAt)}`}
        </Text>
      )}
      {isConfirming && (
        <ConfirmModal
          opened
          title={t`Clear the cache?`}
          message={t`Every server drops this action's stored results. The next calls reach the service.`}
          confirmButtonText={t`Clear cache`}
          errorMessage={errorMessage}
          onConfirm={handleConfirm}
          onClose={handleClose}
        />
      )}
    </>
  );
}
