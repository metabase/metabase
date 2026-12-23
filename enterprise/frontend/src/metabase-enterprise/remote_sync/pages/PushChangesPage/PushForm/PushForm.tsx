import { msgid, ngettext, t } from "ttag";
import _ from "underscore";
import * as Yup from "yup";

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
import { Button, Group, List, Radio, Stack, Text } from "metabase/ui";
import { useExportChangesMutation } from "metabase-enterprise/api";
import type {
  ExportPreflightResponse,
  RemoteSyncDirtyItem,
  RemoteSyncEditor,
} from "metabase-types/api";

import { trackPushChanges } from "../../../analytics";
import type { SyncTask } from "../../../components/AppBarControls/types";
import { getDefaultCommitMessage, getEditorName } from "../utils";

type PushStrategy = "merge" | "overwrite";

type PushFormValues = {
  // An emptied text area sets its value to `undefined`
  message: string | undefined;
  strategy: PushStrategy;
};

function getPushSchema() {
  return Yup.object({
    message: Yup.string(),
    strategy: Yup.string().oneOf(["merge", "overwrite"]),
  });
}

type PushFormProps = {
  items: RemoteSyncDirtyItem[];
  preflight: ExportPreflightResponse;
  isDisabled: boolean;
  onTaskStarted: (task: SyncTask) => void;
  onCancel: () => void;
};

export function PushForm({
  items,
  preflight,
  isDisabled,
  onTaskStarted,
  onCancel,
}: PushFormProps) {
  const defaultMessage = getDefaultCommitMessage(
    useSelector(getApplicationName),
  );
  const [exportChanges] = useExportChangesMutation();

  const handleSubmit = async ({ message, strategy }: PushFormValues) => {
    const isForce = preflight.has_changes && strategy === "overwrite";
    const { task_id } = await exportChanges({
      message: message?.trim() || defaultMessage,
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
        <Stack gap="sm">
          {preflight.has_changes && <RemoteChanges preflight={preflight} />}
          <Group gap="sm" align="flex-end" wrap="nowrap">
            <FormTextarea
              name="message"
              aria-label={t`Commit message`}
              label={
                <>
                  {t`Commit message`}
                  <AttributionNote items={items} />
                </>
              }
              placeholder={defaultMessage}
              autosize
              minRows={1}
              maxRows={4}
              flex={1}
            />
            <Button variant="default" onClick={onCancel}>{t`Cancel`}</Button>
            <FormSubmitButton
              label={t`Commit and push`}
              variant="filled"
              disabled={isDisabled || items.length === 0}
            />
          </Group>
          <FormErrorMessage />
        </Stack>
      </Form>
    </FormProvider>
  );
}

type AttributionNoteProps = {
  items: RemoteSyncDirtyItem[];
};

function AttributionNote({ items }: AttributionNoteProps) {
  const currentUserId = useSelector(getUserId);
  const coAuthors = _.uniq(
    items
      .flatMap((item) => item.changed_by)
      .filter((editor) => editor.id !== currentUserId),
    false,
    (editor: RemoteSyncEditor) => editor.id,
  );
  const names = getNameList(coAuthors.map(getEditorName));

  return (
    <Text component="span" fz="sm" fw="normal" c="text-secondary">
      {" · "}
      {coAuthors.length > 0
        ? ngettext(
            msgid`The commit is authored by you, lists who changed what, and credits ${names} as a co-author.`,
            `The commit is authored by you, lists who changed what, and credits ${names} as co-authors.`,
            coAuthors.length,
          )
        : t`The commit is authored by you and lists who changed what.`}
    </Text>
  );
}

/** The names as they read in a sentence: "A", "A and B" or "A, B, and C". */
function getNameList(names: string[]): string {
  if (names.length <= 1) {
    return names.join("");
  }
  const lastName = names[names.length - 1];
  const otherNames = names.slice(0, -1).join(", ");
  return names.length === 2
    ? t`${otherNames} and ${lastName}`
    : t`${otherNames}, and ${lastName}`;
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
