import { useDebouncedValue } from "@mantine/hooks";
import { useMemo, useState } from "react";
import { t } from "ttag";

import { getErrorStatus } from "metabase/api/client/errors";
import { getErrorMessage } from "metabase/api/utils/errors";
import { useMetadataToasts } from "metabase/common/hooks";
import AttributesS from "metabase/data-studio/data-model/pages/DataModel/TableSection/TableAttributes.module.css";
import { TableSectionGroup } from "metabase/data-studio/data-model/pages/DataModel/TableSection/TableSectionGroup";
import {
  ActionIcon,
  Button,
  Checkbox,
  FixedSizeIcon,
  Group,
  Icon,
  List,
  Modal,
  Select,
  Stack,
  Text,
  TextInput,
  rem,
} from "metabase/ui";
import {
  useCreateConformanceDeclarationMutation,
  usePreviewConformanceDeclarationQuery,
  useUpdateConformanceDeclarationMutation,
} from "metabase-enterprise/api";
import type {
  ConformanceDeclaration,
  ConformanceDeclarationKind,
  ConformanceDeclarationPreview,
  ConformanceDeclarationPreviewMember,
  DatabaseId,
} from "metabase-types/api";

import {
  type MemberKey,
  getAutoAddLabel,
  getDeclarationMemberKeys,
  getDeclarationSampleKey,
  getKeyKindLabel,
  getMemberKey,
  getMemberLabel,
  getModalTitle,
  getPreviewRequest,
  getPreviewSampleKey,
  getSaveRequest,
  getSavedMessage,
  getShardTablesSummary,
  getSubmitLabel,
} from "./utils";

const PREVIEW_DELAY_MS = 300;
const MIN_MEMBER_COUNT = 2;

type GroupingModalProps = {
  databaseId: DatabaseId;
  kind: ConformanceDeclarationKind;
  /** The tables (ids as strings) or schemas to group. Ignored when editing a declaration. */
  initialMemberKeys?: MemberKey[];
  /** The declaration to edit with `PUT`. Without it the form creates one with `POST`. */
  declaration?: ConformanceDeclaration;
  onSaved: (declaration: ConformanceDeclaration) => void;
  onClose: () => void;
};

/**
 * The form that groups tables as a partitioned table, or schemas as shards. `POST declaration/preview` fills it, and
 * it asks again when the members or the pattern change.
 */
export function GroupingModal({
  databaseId,
  kind,
  initialMemberKeys = [],
  declaration,
  onSaved,
  onClose,
}: GroupingModalProps) {
  const isEditing = declaration != null;
  const [memberKeys, setMemberKeys] = useState<MemberKey[]>(() =>
    declaration != null
      ? getDeclarationMemberKeys(declaration)
      : initialMemberKeys,
  );
  // null until the user changes the value: the value then comes from the declaration or the preview
  const [nameInput, setNameInput] = useState<string | null>(null);
  const [patternInput, setPatternInput] = useState<string | null>(null);
  const [autoAddInput, setAutoAddInput] = useState<boolean | null>(null);
  const [sampleKeyInput, setSampleKeyInput] = useState<MemberKey | null>(null);
  const [saveError, setSaveError] = useState<string | null>(null);

  const requestedPattern = patternInput ?? declaration?.pattern ?? undefined;
  const previewRequest = useMemo(
    () =>
      getPreviewRequest({
        databaseId,
        kind,
        memberKeys,
        pattern: requestedPattern,
        declarationId: declaration?.id,
      }),
    [databaseId, kind, memberKeys, requestedPattern, declaration?.id],
  );
  const [debouncedPreviewRequest] = useDebouncedValue(
    previewRequest,
    PREVIEW_DELAY_MS,
  );
  const { data: preview, isFetching: isPreviewFetching } =
    usePreviewConformanceDeclarationQuery(debouncedPreviewRequest);
  const isPreviewCurrent =
    preview != null &&
    !isPreviewFetching &&
    previewRequest === debouncedPreviewRequest;

  const [createDeclaration, { isLoading: isCreating }] =
    useCreateConformanceDeclarationMutation();
  const [updateDeclaration, { isLoading: isUpdating }] =
    useUpdateConformanceDeclarationMutation();
  const isSaving = isCreating || isUpdating;
  const { sendSuccessToast } = useMetadataToasts();

  const name = nameInput ?? declaration?.name ?? preview?.name ?? "";
  const pattern =
    patternInput ?? declaration?.pattern ?? preview?.pattern ?? "";
  const autoAdd = autoAddInput ?? declaration?.auto_add ?? true;

  const members = getShownMembers(preview, memberKeys);
  const sampleOptions = members
    .filter((member) => member.same_columns)
    .map((member) => ({
      value: getMemberKey(member),
      label: getMemberLabel(member),
    }));
  const sampleKey = getSampleKey({
    candidates: [
      sampleKeyInput,
      declaration != null ? getDeclarationSampleKey(declaration) : null,
      preview != null ? getPreviewSampleKey(kind, preview) : null,
    ],
    optionKeys: sampleOptions.map((option) => option.value),
  });
  const matchCount =
    preview?.members.filter((member) => !member.selected).length ?? 0;
  const errors = preview?.errors ?? [];
  const canSave =
    isPreviewCurrent && errors.length === 0 && name.trim() !== "" && !isSaving;

  const handleRemoveMember = (key: MemberKey) => {
    setMemberKeys((keys) => keys.filter((memberKey) => memberKey !== key));
  };

  const handleSubmit = async () => {
    setSaveError(null);
    const request = getSaveRequest({
      databaseId,
      kind,
      name,
      pattern,
      autoAdd,
      memberKeys,
      sampleKey,
    });
    const result =
      declaration != null
        ? await updateDeclaration({
            id: declaration.id,
            name: request.name,
            pattern: request.pattern,
            auto_add: request.auto_add,
            table_ids: request.table_ids,
            schemas: request.schemas,
            sample_table_id: request.sample_table_id,
            sample_schema: request.sample_schema,
          })
        : await createDeclaration(request);

    if (result.data == null) {
      setSaveError(getSaveErrorMessage(result.error));
      return;
    }
    sendSuccessToast(getSavedMessage(kind, isEditing));
    onSaved(result.data);
  };

  const rowProps = {
    className: AttributesS.gridLabelInput,
    classNames: { input: AttributesS.input, label: AttributesS.label },
  };

  // the same parts as the table details of Data Studio: titled cards, and rows with the label left of the control
  return (
    <Modal
      density="relaxed"
      title={getModalTitle(kind, isEditing)}
      opened
      size={rem(560)}
      onClose={onClose}
    >
      <Stack gap="lg" data-testid="grouping-form">
        <TableSectionGroup
          title={kind === "PARTITION" ? t`Tables` : t`Schemas`}
        >
          <MemberList
            kind={kind}
            members={members}
            canRemove={memberKeys.length > MIN_MEMBER_COUNT}
            onRemove={handleRemoveMember}
          />
          {kind === "SHARD" && preview?.tables != null && (
            <ShardTablesSummary preview={preview} />
          )}
        </TableSectionGroup>

        <TableSectionGroup title={t`Grouping`}>
          <div className={AttributesS.container}>
            <TextInput
              {...rowProps}
              label={t`Name`}
              value={name}
              onChange={(event) => setNameInput(event.target.value)}
              data-autofocus
            />
            <TextInput
              {...rowProps}
              label={kind === "PARTITION" ? t`Name pattern` : t`Schema pattern`}
              value={pattern}
              onChange={(event) => setPatternInput(event.target.value)}
            />
            <Select
              {...rowProps}
              label={
                kind === "PARTITION" ? t`Sample partition` : t`Sample shard`
              }
              data={sampleOptions}
              value={sampleKey}
              onChange={setSampleKeyInput}
            />
          </div>

          <Stack gap="xs">
            <Text c="text-secondary" size="sm">
              {kind === "PARTITION"
                ? t`The pattern is a table name with one placeholder: {DATE}, {YYYY_MM}, {NUM} or {KEY}.`
                : t`The pattern is a schema name with one *.`}
              {preview?.key_kind != null && (
                <>
                  {" "}
                  {t`Key:`}{" "}
                  <strong data-testid="key-kind">
                    {getKeyKindLabel(preview.key_kind)}
                  </strong>
                </>
              )}
            </Text>
            <Text c="text-secondary" size="sm">
              {t`Sync reads the columns and values of the sample.`}
            </Text>
          </Stack>

          <Checkbox
            label={getAutoAddLabel(kind, matchCount)}
            checked={autoAdd}
            disabled={pattern.trim() === ""}
            onChange={(event) => setAutoAddInput(event.target.checked)}
          />
        </TableSectionGroup>

        {errors.length > 0 && (
          <Stack gap="xs" data-testid="grouping-errors">
            {errors.map((error) => (
              <Text key={error} c="feedback-negative">
                {error}
              </Text>
            ))}
          </Stack>
        )}
        {saveError != null && (
          <Text c="feedback-negative" data-testid="grouping-save-error">
            {saveError}
          </Text>
        )}

        <Group justify="flex-end">
          <Button onClick={onClose}>{t`Cancel`}</Button>
          <Button
            variant="filled"
            disabled={!canSave}
            loading={isSaving}
            onClick={handleSubmit}
          >
            {getSubmitLabel(kind, isEditing)}
          </Button>
        </Group>
      </Stack>
    </Modal>
  );
}

type MemberListProps = {
  kind: ConformanceDeclarationKind;
  members: ConformanceDeclarationPreviewMember[];
  canRemove: boolean;
  onRemove: (key: MemberKey) => void;
};

function MemberList({ kind, members, canRemove, onRemove }: MemberListProps) {
  return (
    <Stack gap="md" data-testid="grouping-members">
      {members.map((member) => {
        const key = getMemberKey(member);
        const label = getMemberLabel(member);
        return (
          <Stack key={key} gap={2} data-testid="grouping-member">
            <Group justify="space-between" wrap="nowrap">
              <Group gap="sm" wrap="nowrap" miw={0}>
                <FixedSizeIcon
                  name={kind === "PARTITION" ? "table2" : "folder"}
                  c="core-brand"
                />
                <Text data-testid="grouping-member-name">{label}</Text>
              </Group>
              <ActionIcon
                aria-label={t`Remove ${label}`}
                disabled={!canRemove}
                variant="subtle"
                size="sm"
                onClick={() => onRemove(key)}
              >
                <Icon name="close" />
              </ActionIcon>
            </Group>
            {!member.same_columns && (
              <Stack gap={2} pl="xl">
                <Text c="text-secondary" size="sm">
                  {kind === "PARTITION"
                    ? t`Its columns differ, so it stays out of the group.`
                    : t`Its tables differ, so it stays out of the group.`}
                </Text>
                <List size="sm" c="text-secondary">
                  {member.differences.map((difference) => (
                    <List.Item key={difference}>{difference}</List.Item>
                  ))}
                </List>
              </Stack>
            )}
          </Stack>
        );
      })}
    </Stack>
  );
}

function ShardTablesSummary({
  preview,
}: {
  preview: ConformanceDeclarationPreview;
}) {
  const tables = preview.tables ?? [];
  const differentTables = tables.filter((table) => !table.same_columns);
  return (
    <Stack gap={2} data-testid="shard-tables-summary">
      <Text c="text-secondary" size="sm">
        {getShardTablesSummary(
          tables.length - differentTables.length,
          differentTables.length,
        )}
      </Text>
      {differentTables.length > 0 && (
        <List size="sm" c="text-secondary">
          {differentTables.map((table) => (
            <List.Item key={table.name}>{table.name}</List.Item>
          ))}
        </List>
      )}
    </Stack>
  );
}

/** The members of the request as the preview describes them, in the order of the preview. */
function getShownMembers(
  preview: ConformanceDeclarationPreview | undefined,
  memberKeys: MemberKey[],
): ConformanceDeclarationPreviewMember[] {
  return (preview?.members ?? []).filter(
    (member) => member.selected && memberKeys.includes(getMemberKey(member)),
  );
}

/** The first candidate that is still a member with the columns of the group. */
function getSampleKey({
  candidates,
  optionKeys,
}: {
  candidates: (MemberKey | null)[];
  optionKeys: MemberKey[];
}): MemberKey | null {
  return (
    candidates.find((key) => key != null && optionKeys.includes(key)) ?? null
  );
}

function getSaveErrorMessage(error: unknown): string {
  if (getErrorStatus(error) === 403) {
    return t`You need permission to edit the metadata of all these tables to group them.`;
  }
  return getErrorMessage(error, t`Failed to save the grouping`);
}
