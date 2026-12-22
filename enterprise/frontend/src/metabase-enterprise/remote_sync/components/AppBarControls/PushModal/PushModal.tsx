import { useState } from "react";
import { t } from "ttag";
import _ from "underscore";
import * as Yup from "yup";

import { DelayedLoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper/DelayedLoadingAndErrorWrapper";
import { getUserId } from "metabase/current-user";
import {
  Form,
  FormErrorMessage,
  FormProvider,
  FormRadioGroup,
  FormSubmitButton,
  FormTextarea,
} from "metabase/forms";
import { useSelector } from "metabase/redux";
import { getApplicationName } from "metabase/selectors/whitelabel";
import {
  Box,
  Button,
  FocusTrap,
  Group,
  Icon,
  List,
  Modal,
  Paper,
  Radio,
  SegmentedControl,
  Stack,
  Text,
} from "metabase/ui";
import {
  useExportChangesMutation,
  useGetExportPreflightQuery,
  useGetRemoteSyncChangesQuery,
} from "metabase-enterprise/api";
import type {
  ExportPreflightResponse,
  RemoteSyncDirtyItem,
  RemoteSyncDirtyItemKey,
  RemoteSyncEditor,
} from "metabase-types/api";

import { trackPushChanges } from "../../../analytics";
import type { SyncTask } from "../types";

import { ChangeDetails } from "./ChangeDetails";
import { ChangesList } from "./ChangesList";
import S from "./PushModal.module.css";
import type { ChangesGrouping } from "./types";
import { getDefaultCommitMessage, getEditorName } from "./utils";

type PushModalProps = {
  opened: boolean;
  onTaskStarted: (task: SyncTask) => void;
  onClose: () => void;
};

type PushStrategy = "merge" | "overwrite";

type PushFormValues = {
  message: string;
  strategy: PushStrategy;
};

function getPushSchema() {
  return Yup.object({
    message: Yup.string(),
    strategy: Yup.string().oneOf(["merge", "overwrite"]),
  });
}

export function PushModal({ opened, onTaskStarted, onClose }: PushModalProps) {
  return (
    <Modal
      opened={opened}
      title={t`Review and push changes`}
      size="80rem"
      onClose={onClose}
    >
      <FocusTrap.InitialFocus />
      <PushModalBody onTaskStarted={onTaskStarted} onClose={onClose} />
    </Modal>
  );
}

type PushModalBodyProps = {
  onTaskStarted: (task: SyncTask) => void;
  onClose: () => void;
};

function PushModalBody({ onTaskStarted, onClose }: PushModalBodyProps) {
  const applicationName = useSelector(getApplicationName);
  const currentUserId = useSelector(getUserId);
  const defaultMessage = getDefaultCommitMessage(applicationName);
  const {
    data: changes,
    error: changesError,
    isFetching: isFetchingChanges,
  } = useGetRemoteSyncChangesQuery(undefined, {
    refetchOnMountOrArgChange: true,
  });
  const {
    data: preflight,
    error: preflightError,
    isFetching: isFetchingPreflight,
  } = useGetExportPreflightQuery(undefined, {
    refetchOnMountOrArgChange: true,
  });
  const [exportChanges] = useExportChangesMutation();
  const isFetching = isFetchingChanges || isFetchingPreflight;
  const error = changesError ?? preflightError;

  if (isFetching || error != null || changes == null || preflight == null) {
    return <DelayedLoadingAndErrorWrapper loading={isFetching} error={error} />;
  }

  const handleSubmit = async ({ message, strategy }: PushFormValues) => {
    const isForce = preflight.has_changes && strategy === "overwrite";
    const { task_id } = await exportChanges({
      message: message.trim() || defaultMessage,
      merge: preflight.has_changes && strategy === "merge",
      force: isForce,
    }).unwrap();
    trackPushChanges({ triggeredFrom: "app-bar", force: isForce });
    onTaskStarted({ id: task_id, title: t`Pushing changes` });
  };

  return (
    <FormProvider<PushFormValues>
      initialValues={{
        message: "",
        strategy: preflight.clean ? "merge" : "overwrite",
      }}
      validationSchema={getPushSchema()}
      onSubmit={handleSubmit}
    >
      <Form>
        <Stack gap="lg">
          <ReviewChanges items={changes.dirty} />
          {preflight.has_changes && <RemoteChanges preflight={preflight} />}
          <Stack gap="xs">
            <FormTextarea
              name="message"
              label={t`Commit message`}
              placeholder={defaultMessage}
            />
            <AttributionNote
              items={changes.dirty}
              currentUserId={currentUserId}
            />
          </Stack>
          <FormErrorMessage />
          <Group justify="flex-end" gap="sm">
            <Button variant="subtle" onClick={onClose}>{t`Cancel`}</Button>
            <FormSubmitButton label={t`Push`} variant="filled" />
          </Group>
        </Stack>
      </Form>
    </FormProvider>
  );
}

type ReviewChangesProps = {
  items: RemoteSyncDirtyItem[];
};

function ReviewChanges({ items }: ReviewChangesProps) {
  const [grouping, setGrouping] = useState<ChangesGrouping>("location");
  const [selectedKey, setSelectedKey] = useState<RemoteSyncDirtyItemKey | null>(
    null,
  );
  const selectedItem =
    items.find((item) => item.key === selectedKey) ?? items[0];
  const editorCount = _.uniq(
    items.flatMap((item) => item.changed_by.map((editor) => editor.id)),
  ).length;

  return (
    <Paper withBorder radius="sm" className={S.review}>
      <Stack gap={0} className={S.listPane}>
        <Group
          justify="space-between"
          wrap="nowrap"
          px="md"
          py="sm"
          className={S.listHeader}
        >
          <Stack gap={0}>
            <Text fw="bold">{t`Changes`}</Text>
            <Text fz="sm" c="text-secondary">
              {editorCount > 0
                ? t`${items.length} items · ${editorCount} people`
                : t`${items.length} items`}
            </Text>
          </Stack>
          <SegmentedControl
            value={grouping}
            onChange={(value) =>
              setGrouping(value === "person" ? "person" : "location")
            }
            data={[
              { value: "location", label: t`By location` },
              { value: "person", label: t`By person` },
            ]}
          />
        </Group>
        <Box className={S.listBody}>
          <ChangesList
            entities={items}
            grouping={grouping}
            selectedKey={selectedItem?.key}
            onSelect={setSelectedKey}
          />
        </Box>
      </Stack>
      <Box p="md" className={S.detailsPane}>
        {selectedItem ? (
          <ChangeDetails key={selectedItem.key} item={selectedItem} />
        ) : (
          <Text c="text-secondary">{t`There are no changes to push.`}</Text>
        )}
      </Box>
    </Paper>
  );
}

type AttributionNoteProps = {
  items: RemoteSyncDirtyItem[];
  currentUserId: number | undefined;
};

function AttributionNote({ items, currentUserId }: AttributionNoteProps) {
  const coAuthors = _.uniq(
    items
      .flatMap((item) => item.changed_by)
      .filter((editor) => editor.id !== currentUserId),
    false,
    (editor: RemoteSyncEditor) => editor.id,
  );
  const names = coAuthors.map(getEditorName).join(", ");

  return (
    <Group gap="xs" wrap="nowrap" align="flex-start">
      <Icon name="info" c="text-secondary" size={14} mt={2} />
      <Text fz="sm" c="text-secondary">
        {coAuthors.length > 0
          ? t`The commit is authored by you, lists who changed what, and credits ${names} as co-authors.`
          : t`The commit is authored by you and lists who changed what.`}
      </Text>
    </Group>
  );
}

type RemoteChangesProps = {
  preflight: ExportPreflightResponse;
};

function RemoteChanges({ preflight }: RemoteChangesProps) {
  const casualties = [
    ...preflight.force_push_casualties.deleted,
    ...preflight.force_push_casualties.overwritten,
  ];

  return (
    <Stack gap="sm">
      <Text>{t`The branch changed since your last sync.`}</Text>
      <FormRadioGroup name="strategy">
        <Stack gap="sm">
          <Radio
            value="merge"
            label={t`Merge the branch changes and push`}
            description={
              preflight.clean ? (
                t`Your changes and the branch changes don't overlap.`
              ) : (
                <LabelList
                  title={t`Changed both here and on the branch:`}
                  labels={preflight.conflicts}
                />
              )
            }
            disabled={!preflight.clean}
          />
          <Radio
            value="overwrite"
            label={t`Overwrite the branch with your content`}
            description={
              casualties.length > 0 ? (
                <LabelList
                  title={t`Discards the branch changes to:`}
                  labels={casualties}
                />
              ) : undefined
            }
          />
        </Stack>
      </FormRadioGroup>
    </Stack>
  );
}

type LabelListProps = {
  title: string;
  labels: string[];
};

function LabelList({ title, labels }: LabelListProps) {
  return (
    <Stack gap="xs">
      <Text c="inherit" fz="inherit">
        {title}
      </Text>
      <List size="sm">
        {labels.map((label, index) => (
          <List.Item key={`${label}-${index}`}>{label}</List.Item>
        ))}
      </List>
    </Stack>
  );
}
