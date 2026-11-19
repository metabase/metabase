/* eslint-disable @typescript-eslint/no-unsafe-argument, @typescript-eslint/no-unsafe-assignment, @typescript-eslint/no-unsafe-member-access -- FIXME: any-typed values */
import cx from "classnames";
import { useMemo, useState } from "react";
import { match } from "ts-pattern";
import { c, jt, t } from "ttag";
import _ from "underscore";

import {
  skipToken,
  useCloseGroupTableAccessPolicyMutation,
  useGetPermissionsGroupQuery,
  useGetSandboxConversionFailureQuery,
  useGetTableQuery,
  useValidateGroupTableAccessPolicyMutation,
} from "metabase/api";
import { getErrorMessage } from "metabase/api/utils/errors";
import { shouldDisableItemNotInDb } from "metabase/common/components/Pickers/DataPicker";
import { QuestionPickerModal } from "metabase/common/components/Pickers/QuestionPicker";
import { useToggle } from "metabase/common/hooks/use-toggle";
import { useTranslateContent } from "metabase/content-translation/hooks";
import CS from "metabase/css/core/index.css";
import { useMetadataProvider } from "metabase/metadata-store";
import { QuestionLoader } from "metabase/questions/components/QuestionLoader";
import {
  Alert,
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

import { FailedConversionAlert } from "./FailedConversionAlert";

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

type StagedCopy = {
  query: DatasetQuery;
  sourceQuestionId: CardId;
};

const getDraftCopy = (
  draft: GroupTableAccessPolicyWrite | undefined,
): StagedCopy | null =>
  draft?.dataset_query != null && draft.source_question_id != null
    ? { query: draft.dataset_query, sourceQuestionId: draft.source_question_id }
    : null;

const getInitialMode = (
  policy: GroupTableAccessPolicy | undefined,
  draft: GroupTableAccessPolicyWrite | undefined,
): PolicyMode => {
  if (getStagedQuery(draft) != null) {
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
  copy: StagedCopy | null,
  policy: GroupTableAccessPolicy | undefined,
  draft: GroupTableAccessPolicyWrite | undefined,
): GroupTableAccessPolicyForm => {
  if (mode === "saved-question") {
    if (copy != null) {
      return {
        dataset_query: copy.query,
        source_question_id: copy.sourceQuestionId,
      };
    }
    const stagedQuery = getStagedQuery(draft);
    return stagedQuery != null ? { dataset_query: stagedQuery } : {};
  }
  return policy != null && isAttributeOnly(policy)
    ? {}
    : { dataset_query: null };
};

const getSandboxQuery = (
  copy: StagedCopy | null,
  policy: GroupTableAccessPolicy | undefined,
  draft: GroupTableAccessPolicyWrite | undefined,
): DatasetQuery | null =>
  copy?.query ?? getStagedQuery(draft) ?? policy?.dataset_query ?? null;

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
  isRepair?: boolean;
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
  const [copy, setCopy] = useState<StagedCopy | null>(() =>
    getDraftCopy(draft),
  );
  const [copyError, setCopyError] = useState<string | null>(null);
  const [attributeRemappings, setAttributeRemappings] =
    useState<AttributeRemappingsDraft>(
      () => (draft ?? policy)?.attribute_remappings ?? EMPTY_REMAPPINGS,
    );
  const [editorStart, setEditorStart] = useState<EditorStart | null>(null);
  const shouldUseSavedQuestion = mode === "saved-question";

  const policyId = policy?.id ?? draft?.id;
  const writeTarget = {
    ...(policyId != null && { id: policyId }),
    table_id: parseInt(String(params.tableId)),
    group_id: parseInt(String(params.groupId)),
  };
  const write: GroupTableAccessPolicyWrite = {
    ...writeTarget,
    attribute_remappings: getCompleteRemappings(attributeRemappings),
    ...getPolicyForm(mode, copy, policy, draft),
  };
  const isValid = isPolicyValid(write, mode, policy);

  const [isPickerOpen, { turnOn: openPicker, turnOff: closePicker }] =
    useToggle(false);

  const [validatePolicy] = useValidateGroupTableAccessPolicyMutation();
  const [closeSandboxQuery, { isLoading: isCopying }] =
    useCloseGroupTableAccessPolicyMutation();

  const copyQuestion = async (questionId: CardId) => {
    closePicker();
    setCopyError(null);
    try {
      const result = await closeSandboxQuery({
        table_id: writeTarget.table_id,
        source_question_id: questionId,
      }).unwrap();
      match(result)
        .with({ status: "closed" }, ({ dataset_query }) => {
          setCopy({ query: dataset_query, sourceQuestionId: questionId });
          setAttributeRemappings(EMPTY_REMAPPINGS);
        })
        .with({ status: "refused" }, ({ message }) => setCopyError(message))
        .exhaustive();
    } catch (error) {
      setCopyError(getErrorMessage(error, t`An error occurred.`));
    }
  };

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

  const { data: policyTable, isFetching: loadingTable } = useGetTableQuery({
    id: write.table_id,
  });

  const hasSavedQuestionSandboxingFeature = policyTable?.db?.features?.includes(
    "saved-question-sandboxing",
  );

  const isFailedConversion = policy?.conversion_state === "failed";
  const { data: conversionFailure } = useGetSandboxConversionFailureQuery(
    isFailedConversion ? policy.id : skipToken,
    { refetchOnMountOrArgChange: true },
  );
  const { data: group } = useGetPermissionsGroupQuery(write.group_id);
  const tc = useTranslateContent();

  const metadataProvider = useMetadataProvider(policyTable?.db_id ?? null);
  const sandboxQuery = shouldUseSavedQuestion
    ? getSandboxQuery(copy, policy, draft)
    : null;
  const isSandboxQueryEditable = useMemo(
    () =>
      sandboxQuery == null ||
      isEditableSandboxQuery(Lib.fromJsQuery(metadataProvider, sandboxQuery)),
    [metadataProvider, sandboxQuery],
  );
  const targetQuestionSource = useMemo(
    () => (sandboxQuery != null ? getSandboxQuerySource(sandboxQuery) : null),
    [sandboxQuery],
  );

  const openEditor = (start: EditorStart) => {
    setCopyError(null);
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

  const openRepairEditor = () => {
    if (conversionFailure != null && "source_question" in conversionFailure) {
      openEditor({
        query: conversionFailure.source_question.dataset_query,
        remappings: attributeRemappings,
        isNew: true,
        isRepair: true,
      });
    }
  };

  const stageRepairedQuery = async (
    query: DatasetQuery,
    remappings: AttributeRemappingsDraft,
  ) => {
    const result = await closeSandboxQuery({
      table_id: writeTarget.table_id,
      dataset_query: query,
    }).unwrap();
    if (result.status === "refused") {
      throw new Error(
        t`This query can’t be used as a sandbox query. Error details: “${result.message}” Change the query, or write a new one.`,
      );
    }
    onSave({
      ...writeTarget,
      attribute_remappings: getCompleteRemappings(remappings),
      dataset_query: result.dataset_query,
    });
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
      : getPolicyForm(mode, copy, policy, draft);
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

  if (loadingTable) {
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
        {isFailedConversion && sandboxQuery == null && policyTable != null && (
          <FailedConversionAlert
            failure={conversionFailure}
            groupName={group?.name ?? ""}
            tableName={tc(getName(policyTable))}
            hasRemappings={!_.isEmpty(policy.attribute_remappings)}
            onRepair={openRepairEditor}
          />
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
                    <Menu.Item
                      leftSection={<Icon name="copy" />}
                      onClick={openPicker}
                    >
                      {t`Copy a query from an existing question`}
                    </Menu.Item>
                  </Menu.Dropdown>
                </Menu>
              </Group>
            </Group>
            {isCopying && <Loader size="sm" />}
            {copyError != null && (
              <Alert color="error" icon={<Icon name="warning" />}>
                {copyError}
              </Alert>
            )}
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
        <Button onClick={onCancel}>{t`Cancel`}</Button>
        <Button
          variant="filled"
          disabled={!canSave}
          onClick={() => onSave(write)}
        >
          {t`Save`}
        </Button>
      </Modal.Footer>
      {isPickerOpen && policyTable != null && (
        <QuestionPickerModal
          title={t`Copy a query from a question`}
          onChange={(question) => copyQuestion(question.id)}
          onClose={closePicker}
          models={["card", "dataset"]}
          namespaces={[null]}
          searchParams={{ table_db_id: policyTable.db_id }}
          isHiddenItem={shouldDisableItemNotInDb(policyTable.db_id)}
          options={{
            hasLibrary: false,
            hasRootCollection: true,
            hasPersonalCollections: true,
            hasConfirmButtons: true,
            confirmButtonText: t`Copy query`,
          }}
        />
      )}
      {editorStart != null && policyTable != null && (
        <SandboxQueryEditor
          query={editorStart.query}
          remappings={editorStart.remappings}
          attributes={attributes}
          policyTable={policyTable}
          onCancel={closeEditor}
          onDone={editorStart.isRepair ? stageRepairedQuery : stageEditedQuery}
          doneErrorTitle={
            editorStart.isRepair
              ? t`This query can’t be saved as a sandbox query yet`
              : undefined
          }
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
