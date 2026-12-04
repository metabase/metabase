import { useMemo, useState } from "react";
import { t } from "ttag";

import { useMetadataToasts } from "metabase/common/hooks";
import { SHORT_INPUT_WIDTH } from "metabase/data-studio/http-actions/utils";
import { Button, Group, Modal, Select, Stack, Text } from "metabase/ui";
import { useSetDataAppAllowedActionsMutation } from "metabase-enterprise/api";
import type { DataApp, HttpAction } from "metabase-types/api";

type AllowHttpActionModalProps = {
  app: DataApp;
  /** The live HTTP actions. */
  httpActions: HttpAction[];
  onClose: () => void;
};

export function AllowHttpActionModal({
  app,
  httpActions,
  onClose,
}: AllowHttpActionModalProps) {
  const [selectedAction, setSelectedAction] = useState<HttpAction>();
  const [setAllowedActions, { isLoading }] =
    useSetDataAppAllowedActionsMutation();
  const { sendErrorToast } = useMetadataToasts();

  const options = useMemo(
    () =>
      httpActions
        .filter((action) => !app.allowed_actions.includes(action.entity_id))
        .map((action) => ({ value: action.entity_id, label: action.name })),
    [httpActions, app.allowed_actions],
  );

  const handleAllow = async () => {
    if (selectedAction === undefined) {
      return;
    }
    const { error } = await setAllowedActions({
      slug: app.slug,
      entity_ids: [...app.allowed_actions, selectedAction.entity_id],
    });
    if (error) {
      sendErrorToast(t`Failed to allow ${selectedAction.name}`);
    } else {
      onClose();
    }
  };

  return (
    <Modal
      title={t`Allow an HTTP action in ${app.name}`}
      opened
      onClose={onClose}
    >
      <Stack gap="lg" mt="sm">
        <Text>{t`Anyone who can open the app will be able to run it.`}</Text>
        <Select
          label={t`HTTP action`}
          placeholder={t`Pick an HTTP action`}
          data={options}
          value={selectedAction?.entity_id ?? null}
          searchable
          nothingFoundMessage={t`No HTTP actions to allow`}
          w={SHORT_INPUT_WIDTH}
          onChange={(entityId) =>
            setSelectedAction(
              httpActions.find((action) => action.entity_id === entityId),
            )
          }
        />
        <Group justify="flex-end" gap="md">
          <Button onClick={onClose}>{t`Cancel`}</Button>
          <Button
            variant="filled"
            loading={isLoading}
            disabled={selectedAction === undefined}
            onClick={handleAllow}
          >
            {t`Allow`}
          </Button>
        </Group>
      </Stack>
    </Modal>
  );
}
