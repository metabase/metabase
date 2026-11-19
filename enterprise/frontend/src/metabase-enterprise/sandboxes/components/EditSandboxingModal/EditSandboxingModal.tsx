/* eslint-disable @typescript-eslint/no-unsafe-argument, @typescript-eslint/no-unsafe-assignment, @typescript-eslint/no-unsafe-member-access -- FIXME: any-typed values */
import cx from "classnames";
import { useMemo, useState } from "react";
import { useAsyncFn } from "react-use";
import { c, jt, t } from "ttag";
import _ from "underscore";

import {
  skipToken,
  useGetCardQuery,
  useGetPermissionsGroupQuery,
  useGetTableQuery,
  useValidateGroupTableAccessPolicyMutation,
} from "metabase/api";
import { getErrorMessage } from "metabase/api/utils/errors";
import { ActionButton } from "metabase/common/components/ActionButton";
import {
  QuestionPickerModal,
  getQuestionPickerValue,
} from "metabase/common/components/Pickers/QuestionPicker";
import { useToggle } from "metabase/common/hooks/use-toggle";
import { useTranslateContent } from "metabase/content-translation/hooks";
import CS from "metabase/css/core/index.css";
import { useMetadataProvider } from "metabase/metadata-store";
import { QuestionLoader } from "metabase/questions/components/QuestionLoader";
import {
  ActionIcon,
  Box,
  Button,
  Center,
  Group,
  Icon,
  Loader,
  Menu,
  Modal,
  Radio,
  Stack,
  Text,
} from "metabase/ui";
import * as Urls from "metabase/urls";
import { getName } from "metabase/utils/name";
import { useTableCard } from "metabase-enterprise/sandboxes/hooks/use-table-card";
import type {
  AttributeRemappingsDraft,
  GroupTableAccessPolicyParams,
  PolicyQuestionSource,
} from "metabase-enterprise/sandboxes/types";
import {
  getNewNativeSandboxQuery,
  getSandboxQuerySource,
  isEditableSandboxQuery,
  setsSandboxQuery,
} from "metabase-enterprise/sandboxes/utils";
import * as Lib from "metabase-lib";
import type {
  Card,
  CardId,
  DatasetQuery,
  GroupId,
  GroupTableAccessPolicy,
  GroupTableAccessPolicyForm,
  GroupTableAccessPolicyWrite,
  IconName,
  ParameterTarget,
  Table,
  UserAttributeKey,
} from "metabase-types/api";

import {
  AttributeOptionsEmptyState,
  DataAttributeMappingEditor,
} from "../AttributeMappingEditor";
import { SandboxQueryEditor } from "../SandboxQueryEditor";
import { SandboxQueryPreview } from "../SandboxQueryPreview";

import S from "./EditSandboxingModal.module.css";

const POLICY_MODES = ["column", "saved-question"] as const;
type PolicyMode = (typeof POLICY_MODES)[number];

const isPolicyMode = (value: string): value is PolicyMode =>
  POLICY_MODES.some((mode) => mode === value);

const EMPTY_REMAPPINGS: AttributeRemappingsDraft = { "": null };

const hasSandboxQuery = (policy: GroupTableAccessPolicy | undefined) =>
  policy?.dataset_query != null;

const isAttributeOnly = (policy: GroupTableAccessPolicy) =>
  !hasSandboxQuery(policy) && policy.conversion_state !== "failed";

const getStagedQuery = (draft: GroupTableAccessPolicyWrite | undefined) =>
  draft?.dataset_query ?? null;

const getInitialMode = (
  policy: GroupTableAccessPolicy | undefined,
  draft: GroupTableAccessPolicyWrite | undefined,
): PolicyMode => {
  if (draft?.source_question_id != null || getStagedQuery(draft) != null) {
    return "saved-question";
  }
  if (draft?.dataset_query === null) {
    return "column";
  }
  return policy == null || isAttributeOnly(policy)
    ? "column"
    : "saved-question";
};

const getPolicyForm = (
  mode: PolicyMode,
  copiedQuestionId: CardId | null,
  policy: GroupTableAccessPolicy | undefined,
  draft: GroupTableAccessPolicyWrite | undefined,
): GroupTableAccessPolicyForm => {
  if (mode === "saved-question") {
    if (copiedQuestionId != null) {
      return { source_question_id: copiedQuestionId };
    }
    const stagedQuery = getStagedQuery(draft);
    return stagedQuery != null ? { dataset_query: stagedQuery } : {};
  }
  return policy != null && isAttributeOnly(policy)
    ? {}
    : { dataset_query: null };
};

const getSandboxQuery = (
  copiedQuestionId: CardId | null,
  copiedQuestion: Card | undefined,
  policy: GroupTableAccessPolicy | undefined,
  draft: GroupTableAccessPolicyWrite | undefined,
): DatasetQuery | null => {
  if (copiedQuestionId != null) {
    return copiedQuestion?.dataset_query ?? null;
  }
  return getStagedQuery(draft) ?? policy?.dataset_query ?? null;
};

const getTargetQuestionSource = (
  copiedQuestionId: CardId | null,
  sandboxQuery: DatasetQuery | null,
): PolicyQuestionSource | null => {
  if (sandboxQuery != null) {
    return getSandboxQuerySource(sandboxQuery);
  }
  if (copiedQuestionId != null) {
    return { questionId: copiedQuestionId };
  }
  return null;
};

const isSameQuery = (
  metadataProvider: Lib.MetadataProvider,
  query: DatasetQuery,
  otherQuery: DatasetQuery,
) =>
  query === otherQuery ||
  _.isEqual(
    Lib.toJsQuery(Lib.fromJsQuery(metadataProvider, query)),
    Lib.toJsQuery(Lib.fromJsQuery(metadataProvider, otherQuery)),
  );

const getCompleteRemappings = (
  remappings: AttributeRemappingsDraft,
): GroupTableAccessPolicyWrite["attribute_remappings"] =>
  Object.fromEntries(
    Object.entries(remappings).filter(
      (entry): entry is [UserAttributeKey, ParameterTarget] =>
        entry[0] !== "" && Array.isArray(entry[1]),
    ),
  );

const isPolicyValid = (
  write: GroupTableAccessPolicyWrite,
  mode: PolicyMode,
  policy: GroupTableAccessPolicy | undefined,
) => {
  if (mode === "saved-question") {
    return (
      write.source_question_id != null ||
      write.dataset_query != null ||
      hasSandboxQuery(policy)
    );
  }

  return Object.entries(write.attribute_remappings).length > 0;
};

type EditorStart = {
  query: DatasetQuery;
  remappings: AttributeRemappingsDraft;
  isNew: boolean;
};

export interface EditSandboxingModalProps {
  policy?: GroupTableAccessPolicy;
  draft?: GroupTableAccessPolicyWrite;
  attributes: UserAttributeKey[];
  params: GroupTableAccessPolicyParams;
  onCancel: () => void;
  onSave: (write: GroupTableAccessPolicyWrite) => void;
  onEditingChange?: (isEditing: boolean) => void;
}

const EditSandboxingModal = ({
  policy,
  draft,
  attributes,
  params,
  onCancel,
  onSave,
  onEditingChange,
}: EditSandboxingModalProps) => {
  const [mode, setMode] = useState<PolicyMode>(() =>
    getInitialMode(policy, draft),
  );
  const [copiedQuestionId, setCopiedQuestionId] = useState<CardId | null>(
    draft?.source_question_id ?? null,
  );
  const [attributeRemappings, setAttributeRemappings] =
    useState<AttributeRemappingsDraft>(
      () => (draft ?? policy)?.attribute_remappings ?? EMPTY_REMAPPINGS,
    );
  const [editorStart, setEditorStart] = useState<EditorStart | null>(null);
  const shouldUseSavedQuestion = mode === "saved-question";
  const questionId = shouldUseSavedQuestion ? copiedQuestionId : null;

  const policyId = policy?.id ?? draft?.id;
  const writeTarget = {
    ...(policyId != null && { id: policyId }),
    table_id: parseInt(String(params.tableId)),
    group_id: parseInt(String(params.groupId)),
  };
  const write: GroupTableAccessPolicyWrite = {
    ...writeTarget,
    attribute_remappings: getCompleteRemappings(attributeRemappings),
    ...getPolicyForm(mode, copiedQuestionId, policy, draft),
  };
  const isValid = isPolicyValid(write, mode, policy);

  const [showPickerModal, { turnOn: showModal, turnOff: hideModal }] =
    useToggle(false);

  const [validatePolicy] = useValidateGroupTableAccessPolicyMutation();

  const [{ error }, savePolicy] = useAsyncFn(async () => {
    if (write.source_question_id != null) {
      await validatePolicy({
        table_id: write.table_id,
        source_question_id: write.source_question_id,
      }).unwrap();
    }
    onSave(write);
  }, [write, validatePolicy]);

  const remainingAttributesOptions = attributes.filter(
    (attribute) => !(attribute in attributeRemappings),
  );

  const hasAttributesOptions = attributes.length > 0;
  const hasValidMappings = Object.keys(write.attribute_remappings).length > 0;

  const canSave =
    isValid &&
    (policy == null ||
      setsSandboxQuery(write) ||
      !_.isEqual(policy.attribute_remappings, write.attribute_remappings));

  const { data: policyCard, isFetching: loadingCard } = useGetCardQuery(
    questionId != null ? { id: questionId } : skipToken,
  );
  const { data: policyTable, isFetching: loadingTable } = useGetTableQuery({
    id: write.table_id,
  });

  const hasSavedQuestionSandboxingFeature = policyTable?.db?.features?.includes(
    "saved-question-sandboxing",
  );

  const metadataProvider = useMetadataProvider(policyTable?.db_id ?? null);
  const sandboxQuery = shouldUseSavedQuestion
    ? getSandboxQuery(copiedQuestionId, policyCard, policy, draft)
    : null;
  const isSandboxQueryEditable = useMemo(
    () =>
      sandboxQuery == null ||
      isEditableSandboxQuery(Lib.fromJsQuery(metadataProvider, sandboxQuery)),
    [metadataProvider, sandboxQuery],
  );
  const targetQuestionSource = useMemo(
    () =>
      shouldUseSavedQuestion
        ? getTargetQuestionSource(copiedQuestionId, sandboxQuery)
        : null,
    [shouldUseSavedQuestion, copiedQuestionId, sandboxQuery],
  );

  const openEditor = (start: EditorStart) => {
    setEditorStart(start);
    onEditingChange?.(true);
  };

  const tableCard = useTableCard(policyTable);

  const openNewQueryEditor = (query: DatasetQuery) =>
    openEditor({ query, remappings: EMPTY_REMAPPINGS, isNew: true });

  const closeEditor = () => {
    setEditorStart(null);
    onEditingChange?.(false);
  };

  const stageEditedQuery = async (
    query: DatasetQuery,
    remappings: AttributeRemappingsDraft,
  ) => {
    const isEdited =
      editorStart?.isNew ||
      sandboxQuery == null ||
      !isSameQuery(metadataProvider, query, sandboxQuery);
    const policyForm: GroupTableAccessPolicyForm = isEdited
      ? { dataset_query: query }
      : getPolicyForm(mode, copiedQuestionId, policy, draft);
    if (
      policyForm.dataset_query != null ||
      policyForm.source_question_id != null
    ) {
      await validatePolicy({
        table_id: writeTarget.table_id,
        ...policyForm,
      }).unwrap();
    }
    onSave({
      ...writeTarget,
      attribute_remappings: getCompleteRemappings(remappings),
      ...policyForm,
    });
  };

  if (loadingCard || loadingTable) {
    return (
      <Center>
        <Loader />
      </Center>
    );
  }

  return (
    <>
      <Stack gap="xl">
        <div>
          {hasSavedQuestionSandboxingFeature ? (
            <div>
              <div className={CS.pb2}>
                {t`When the following rules are applied, this group will see a customized version of the table.`}
              </div>
              <div className={CS.pb4}>
                {t`These rules don’t apply to native queries.`}
              </div>
              <h4
                className={CS.pb1}
              >{t`How do you want to filter this table?`}</h4>
              <Radio.Group
                value={mode}
                onChange={(value) => {
                  if (isPolicyMode(value)) {
                    setMode(value);
                  }
                }}
              >
                <Stack gap="sm">
                  <Radio
                    value="column"
                    label={t`Filter by a column in the table`}
                  />
                  <Radio
                    value="saved-question"
                    label={t`Use a saved question to create a custom view for this table`}
                  />
                </Stack>
              </Radio.Group>
            </div>
          ) : (
            <div>
              <div className={CS.pb2}>
                {t`Users in this group will only see rows where the selected column matches their user attribute value.`}
              </div>
              <div>{t`This rule doesn't apply to native queries`}</div>
            </div>
          )}
        </div>
        {shouldUseSavedQuestion && (
          <div>
            <div className={CS.pb2}>
              {t`Pick a saved question that returns the custom view of this table that these users should see.`}
            </div>
            <Box pos="relative">
              <Button
                data-testid="custom-view-picker-button"
                onClick={showModal}
                fullWidth
                rightSection={policyCard ? undefined : <Icon name="ellipsis" />}
                classNames={{
                  root: S.policyCardButton,
                  inner: S.policyCardButtonInner,
                  label: policyCard ? S.policyCardLabel : undefined,
                }}
              >
                {policyCard?.name ?? t`Select a question`}
              </Button>
              {policyCard && (
                <Menu position="bottom-end">
                  <Menu.Target>
                    <ActionIcon
                      variant="subtle"
                      size="sm"
                      aria-label={t`Question options`}
                      className={S.optionsButton}
                    >
                      <Icon name="ellipsis" />
                    </ActionIcon>
                  </Menu.Target>
                  <Menu.Dropdown>
                    <Menu.Item
                      component="a"
                      href={Urls.card(policyCard)}
                      target="_blank"
                      rel="noreferrer"
                      leftSection={<Icon name="external" />}
                    >
                      {t`Go to question`}
                    </Menu.Item>
                    <Menu.Item
                      onClick={showModal}
                      leftSection={<Icon name="refresh" />}
                    >
                      {t`Replace`}
                    </Menu.Item>
                  </Menu.Dropdown>
                </Menu>
              )}
            </Box>
            {showPickerModal && (
              <QuestionPickerModal
                value={
                  policyCard ? getQuestionPickerValue(policyCard) : undefined
                }
                onChange={(newCard) => {
                  setCopiedQuestionId(newCard.id);
                  hideModal();
                }}
                onClose={hideModal}
                models={["card", "dataset"]}
                namespaces={[null]}
                options={{
                  hasLibrary: false,
                  hasRootCollection: true,
                  hasPersonalCollections: true,
                  hasConfirmButtons: true,
                }}
              />
            )}
          </div>
        )}
        {shouldUseSavedQuestion && policyTable != null && (
          <Stack gap="sm">
            <Group justify="space-between">
              <Text fw="bold">{t`Sandbox query`}</Text>
              <Group gap="sm">
                {sandboxQuery != null && (
                  <Button
                    size="compact-sm"
                    leftSection={<Icon name="pencil" />}
                    disabled={!isSandboxQueryEditable}
                    onClick={() =>
                      openEditor({
                        query: sandboxQuery,
                        remappings: attributeRemappings,
                        isNew: false,
                      })
                    }
                  >
                    {t`Edit query`}
                  </Button>
                )}
                <Menu position="bottom-end">
                  <Menu.Target>
                    <Button size="compact-sm" leftSection={<Icon name="add" />}>
                      {t`New query`}
                    </Button>
                  </Menu.Target>
                  <Menu.Dropdown>
                    <Menu.Item
                      leftSection={<Icon name="notebook" />}
                      disabled={tableCard == null}
                      onClick={() =>
                        tableCard != null &&
                        openNewQueryEditor(tableCard.dataset_query)
                      }
                    >
                      {t`Use the notebook editor`}
                    </Menu.Item>
                    <Menu.Item
                      leftSection={<Icon name="sql" />}
                      onClick={() =>
                        openNewQueryEditor(
                          getNewNativeSandboxQuery(
                            policyTable.db_id,
                            metadataProvider,
                          ),
                        )
                      }
                    >
                      {t`Use a native query`}
                    </Menu.Item>
                  </Menu.Dropdown>
                </Menu>
              </Group>
            </Group>
            {sandboxQuery != null && !isSandboxQueryEditable && (
              <Text size="sm" c="text-secondary">
                {t`This query builds on a native query, so it can’t be edited. Replace it with a new query instead.`}
              </Text>
            )}
            {sandboxQuery != null && (
              <SandboxQueryPreview
                databaseId={policyTable.db_id}
                query={sandboxQuery}
              />
            )}
          </Stack>
        )}
        {!shouldUseSavedQuestion &&
          (hasAttributesOptions || hasValidMappings ? (
            <DataAttributeMappingEditor
              value={attributeRemappings}
              policyTable={policyTable}
              onChange={setAttributeRemappings}
              shouldUseSavedQuestion={false}
              questionSource={null}
              attributesOptions={remainingAttributesOptions}
            />
          ) : (
            <AttributeOptionsEmptyState
              title={t`For this option to work, your users need to have some attributes`}
            />
          ))}
        {isValid && (
          <PolicySummary
            write={write}
            questionSource={targetQuestionSource}
            policyTable={policyTable}
          />
        )}
      </Stack>

      <Modal.Footer>
        {error && (
          <Text c="feedback-negative" flex={1}>
            {getErrorMessage(error, t`An error occurred.`)}
          </Text>
        )}
        <Button onClick={onCancel}>{t`Cancel`}</Button>
        <ActionButton
          actionFn={savePolicy}
          variant="filled"
          disabled={!canSave}
        >
          {t`Save`}
        </ActionButton>
      </Modal.Footer>
      {editorStart != null && policyTable != null && (
        <SandboxQueryEditor
          query={editorStart.query}
          remappings={editorStart.remappings}
          attributes={attributes}
          policyTable={policyTable}
          onCancel={closeEditor}
          onDone={stageEditedQuery}
        />
      )}
    </>
  );
};

// eslint-disable-next-line import/no-default-export -- deprecated usage
export default EditSandboxingModal;

interface SummaryRowProps {
  icon: IconName;
  content: React.ReactNode;
}

const SummaryRow = ({ icon, content }: SummaryRowProps) => (
  <div className={cx(CS.flex, CS.alignCenter)}>
    <Icon className={CS.p1} name={icon} />
    <span>{content}</span>
  </div>
);

const PermissionsGroupName = ({ groupId }: { groupId: GroupId }) => {
  const { data: group } = useGetPermissionsGroupQuery(groupId);
  return group ? <span>{group.name}</span> : null;
};

interface PolicySummaryProps {
  write: GroupTableAccessPolicyWrite;
  questionSource: PolicyQuestionSource | null;
  policyTable: Table | undefined;
}

const PolicySummary = ({
  write,
  questionSource,
  policyTable,
}: PolicySummaryProps) => {
  const tc = useTranslateContent();
  const headingId = _.uniqueId();
  return (
    <div aria-labelledby={headingId}>
      <div
        id={headingId}
        className={cx(CS.px1, CS.pb2, CS.textUppercase, CS.textSmall)}
      >
        {t`Summary`}
      </div>
      <SummaryRow
        icon="group"
        content={jt`Users in ${(
          <strong key="group-name">
            <PermissionsGroupName groupId={write.group_id} />
          </strong>
        )} can view`}
      />
      <SummaryRow
        icon="table"
        content={
          questionSource != null
            ? t`rows returned by this sandbox's query`
            : jt`rows in the ${(
                <strong key="table-name">{tc(getName(policyTable))}</strong>
              )} table`
        }
      />
      {Object.entries(write.attribute_remappings).map(
        ([attribute, target], index) => (
          <SummaryRow
            key={attribute}
            icon="funnel_outline"
            content={
              index === 0
                ? jt`where ${(
                    <TargetName
                      key="target"
                      questionSource={questionSource}
                      policyTable={policyTable}
                      target={target}
                    />
                  )} equals ${(
                    <span key="attr" className={CS.textCode}>
                      {attribute}
                    </span>
                  )}`
                : jt`and ${(
                    <TargetName
                      key="target"
                      questionSource={questionSource}
                      policyTable={policyTable}
                      target={target}
                    />
                  )} equals ${(
                    <span key="attr" className={CS.textCode}>
                      {attribute}
                    </span>
                  )}`
            }
          />
        ),
      )}
    </div>
  );
};

interface TargetNameProps {
  questionSource: PolicyQuestionSource | null;
  policyTable: Table | undefined;
  target: any[];
}

const TargetName = ({
  questionSource,
  policyTable,
  target,
}: TargetNameProps) => {
  const tableCard = useTableCard(policyTable);
  if (Array.isArray(target)) {
    if (
      (target[0] === "variable" || target[0] === "dimension") &&
      target[1][0] === "template-tag"
    ) {
      return (
        <span>
          {c(
            "{0} is a name of a variable being used by row and column security",
          ).jt`${<strong key="strong">{target[1][1]}</strong>} variable`}
        </span>
      );
    } else if (target[0] === "dimension") {
      const fieldRef = target[1];

      return (
        <QuestionLoader
          questionHash={undefined}
          questionId={questionSource?.questionId}
          questionObject={
            questionSource ? (questionSource.questionObject ?? null) : tableCard
          }
          includeSensitiveFields
        >
          {({ question }) => {
            if (!question) {
              return null;
            }

            const query = question.query();
            const stageIndex = -1;
            const columns = Lib.visibleColumns(query, stageIndex);
            const [index] = Lib.findColumnIndexesFromLegacyRefs(
              query,
              stageIndex,
              columns,
              [fieldRef],
            );
            const column = columns[index];
            if (!column) {
              return null;
            }

            const columnInfo = Lib.displayInfo(query, stageIndex, column);
            return (
              <span>
                {c(
                  "{0} is a name of a field being used by row and column security",
                )
                  .jt`${<strong key="strong">{columnInfo.displayName}</strong>} field`}
              </span>
            );
          }}
        </QuestionLoader>
      );
    }
  }
  return <strong>[{t`Unknown target`}]</strong>;
};
