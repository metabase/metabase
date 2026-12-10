import cx from "classnames";
import { useMemo, useState } from "react";
import { c, jt, t } from "ttag";
import _ from "underscore";

import {
  skipToken,
  useCopySandboxQuestionsMutation,
  useGetPermissionsGroupQuery,
  useGetSandboxUpgradeFailureQuery,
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
  SandboxDraft,
  SandboxQueryDraft,
} from "metabase-enterprise/sandboxes/types";
import {
  getNewNativeSandboxQuery,
  getReachedQuestions,
  getSandboxQueryCard,
  hasAnyRemapping,
  setsSandboxQuery,
} from "metabase-enterprise/sandboxes/utils";
import * as Lib from "metabase-lib";
import type {
  CardId,
  DatasetQuery,
  GroupId,
  GroupTableAccessPolicy,
  GroupTableAccessPolicyWrite,
  IconName,
  ParameterTarget,
  Table,
  TableId,
  UnsavedCard,
  UserAttributeKey,
} from "metabase-types/api";

import {
  AttributeOptionsEmptyState,
  DataAttributeMappingEditor,
} from "../AttributeMappingEditor";
import {
  SandboxQueryEditor,
  type SandboxQueryEditorResult,
} from "../SandboxQueryEditor";
import { SandboxQueryPreview, SandboxQueryRows } from "../SandboxQueryPreview";
import { SandboxSnapshots } from "../SandboxSnapshots";

import { SandboxUpgradeFailureAlert } from "./SandboxUpgradeFailureAlert";

type PolicyMode = "column" | "query";

const EMPTY_REMAPPINGS: AttributeRemappingsDraft = { "": null };

type StagedQuery = SandboxQueryDraft & {
  /** The saved question `query` was copied from; `undefined` keeps the one the sandbox has. */
  sourceQuestionId: CardId | null | undefined;
};

const getStoredQuery = (policy: GroupTableAccessPolicy | undefined) =>
  policy?.questions[0]?.query ?? null;

const isFailedUpgrade = (policy: GroupTableAccessPolicy | undefined) =>
  policy?.upgrade_failure != null;

const getDraftQuery = (draft: SandboxDraft | undefined): StagedQuery | null =>
  draft?.write.query != null
    ? {
        query: draft.write.query,
        questions: draft.questions,
        sourceQuestionId: draft.write.source_question_id,
      }
    : null;

const getInitialMode = (
  policy: GroupTableAccessPolicy | undefined,
  draft: SandboxDraft | undefined,
): PolicyMode => {
  if (draft?.write.query != null) {
    return "query";
  }
  if (draft?.write.query === null) {
    return "column";
  }
  return getStoredQuery(policy) != null || isFailedUpgrade(policy)
    ? "query"
    : "column";
};

type PolicyForm = Pick<
  GroupTableAccessPolicyWrite,
  "query" | "source_question_id"
>;

/** The keys of a write that set the sandbox's query. Without them, the stored query stays. */
const getPolicyForm = (
  mode: PolicyMode,
  staged: StagedQuery | null,
  policy: GroupTableAccessPolicy | undefined,
): PolicyForm => {
  if (mode === "query") {
    if (staged == null) {
      return {};
    }
    return {
      query: staged.query,
      ...(staged.sourceQuestionId !== undefined && {
        source_question_id: staged.sourceQuestionId,
      }),
    };
  }
  return getStoredQuery(policy) != null || isFailedUpgrade(policy)
    ? { query: null }
    : {};
};

const getCompleteRemappings = (
  remappings: AttributeRemappingsDraft,
): GroupTableAccessPolicy["attribute_remappings"] =>
  Object.fromEntries(
    Object.entries(remappings).filter(
      (entry): entry is [UserAttributeKey, ParameterTarget] =>
        entry[0] !== "" && Array.isArray(entry[1]),
    ),
  );

type EditorStart = SandboxQueryDraft & {
  remappings: AttributeRemappingsDraft;
  isNew: boolean;
};

export interface EditSandboxingModalProps {
  policy?: GroupTableAccessPolicy;
  /** The sandbox as the permissions page has it staged. */
  draft?: SandboxDraft;
  attributes: UserAttributeKey[];
  params: { groupId: GroupId; tableId: TableId };
  onCancel: () => void;
  /** Stages the sandbox on the permissions page. */
  onSave: (draft: SandboxDraft) => void;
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
  const [staged, setStaged] = useState<StagedQuery | null>(() =>
    getDraftQuery(draft),
  );
  const [copyError, setCopyError] = useState<string | null>(null);
  const [attributeRemappings, setAttributeRemappings] =
    useState<AttributeRemappingsDraft>(
      () =>
        draft?.write.attribute_remappings ??
        policy?.attribute_remappings ??
        EMPTY_REMAPPINGS,
    );
  const [editorStart, setEditorStart] = useState<EditorStart | null>(null);
  const usesQuery = mode === "query";

  const policyId = policy?.id ?? draft?.write.id;
  const storedQuery = getStoredQuery(policy);
  const sandboxQuery = usesQuery ? (staged?.query ?? storedQuery) : null;
  const sandboxQuestions = useMemo(
    () => staged?.questions ?? policy?.questions.slice(1) ?? [],
    [staged, policy],
  );
  const write: GroupTableAccessPolicyWrite = {
    ...(policyId != null && { id: policyId }),
    table_id: params.tableId,
    group_id: params.groupId,
    attribute_remappings: getCompleteRemappings(attributeRemappings),
    ...getPolicyForm(mode, staged, policy),
  };
  const hasValidMappings =
    Object.keys(write.attribute_remappings ?? {}).length > 0;
  const isValid = usesQuery ? sandboxQuery != null : hasValidMappings;

  const [isPickerOpen, { turnOn: openPicker, turnOff: closePicker }] =
    useToggle(false);

  const [copySandboxQuestions, { isLoading: isCopying }] =
    useCopySandboxQuestionsMutation();
  const [validateWrite, { isLoading: isValidating }] =
    useValidateGroupTableAccessPolicyMutation();
  const [saveError, setSaveError] = useState<string | null>(null);

  const isUnrepaired =
    isFailedUpgrade(policy) &&
    staged == null &&
    draft?.write.query === undefined;
  const {
    data: upgradeFailure,
    error: upgradeFailureError,
    isLoading: isLoadingUpgradeFailure,
  } = useGetSandboxUpgradeFailureQuery(
    policy != null && isUnrepaired ? policy.id : skipToken,
  );

  const copyQuestion = async (
    questionId: CardId,
    { keepsRemappings = false }: { keepsRemappings?: boolean } = {},
  ) => {
    closePicker();
    setCopyError(null);
    try {
      const { questions } = await copySandboxQuestions({
        card_ids: [questionId],
      }).unwrap();
      const [copy] = questions;
      if (copy?.query == null) {
        setCopyError(t`This question has no query to copy.`);
        return;
      }
      setStaged({
        query: copy.query,
        questions: getReachedQuestions(copy.question_ids, questions),
        sourceQuestionId: questionId,
      });
      setMode("query");
      if (!keepsRemappings) {
        setAttributeRemappings(EMPTY_REMAPPINGS);
      }
    } catch (error) {
      setCopyError(getErrorMessage(error, t`An error occurred.`));
    }
  };

  const save = async () => {
    setSaveError(null);
    try {
      await validateWrite(write).unwrap();
    } catch (error) {
      setSaveError(getErrorMessage(error, t`An error occurred.`));
      return;
    }
    onSave({ write, questions: usesQuery ? sandboxQuestions : [] });
  };

  const remainingAttributesOptions = attributes.filter(
    (attribute) => !(attribute in attributeRemappings),
  );

  const hasAttributesOptions = attributes.length > 0;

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

  const metadataProvider = useMetadataProvider(policyTable?.db_id ?? null);
  const queryCard = useMemo(
    () => (sandboxQuery != null ? getSandboxQueryCard(sandboxQuery) : null),
    [sandboxQuery],
  );

  const openEditor = (start: EditorStart) => {
    setCopyError(null);
    setEditorStart(start);
    onEditingChange?.(true);
  };

  const tableCard = useTableCard(policyTable);

  const openNewQueryEditor = (query: DatasetQuery) =>
    openEditor({
      query,
      questions: [],
      remappings: EMPTY_REMAPPINGS,
      isNew: true,
    });

  const closeEditor = () => {
    setEditorStart(null);
    onEditingChange?.(false);
  };

  const stageEditedQuery = ({
    query,
    questions,
    remappings,
  }: SandboxQueryEditorResult) => {
    if (editorStart?.isNew) {
      setStaged({ query, questions, sourceQuestionId: null });
    } else if (!_.isEqual(query, editorStart?.query)) {
      setStaged({
        query,
        questions,
        sourceQuestionId: staged?.sourceQuestionId,
      });
    }
    setAttributeRemappings(remappings);
    closeEditor();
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
        {isUnrepaired && (
          <SandboxUpgradeFailureAlert
            failure={upgradeFailure}
            failureError={
              upgradeFailureError != null
                ? getErrorMessage(upgradeFailureError, t`An error occurred.`)
                : undefined
            }
            isLoadingFailure={isLoadingUpgradeFailure}
            hasRemappings={hasAnyRemapping(attributeRemappings)}
            isCopying={isCopying}
            onCopyAgain={(question) =>
              copyQuestion(question.id, { keepsRemappings: true })
            }
          />
        )}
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
                onChange={(value) =>
                  setMode(value === "column" ? "column" : "query")
                }
              >
                <Stack gap="sm">
                  <Radio
                    value="column"
                    label={t`Filter by a column in the table`}
                  />
                  <Radio
                    value="query"
                    label={t`Use a query to create a custom view for this table`}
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
        {copyError != null && (
          <Alert color="error" icon={<Icon name="warning" />}>
            {copyError}
          </Alert>
        )}
        {usesQuery && policyTable != null && (
          <Stack gap="sm">
            <Group justify="space-between">
              <Text fw="bold">{t`Sandbox query`}</Text>
              <Group gap="sm">
                {sandboxQuery != null && (
                  <Button
                    size="compact-sm"
                    leftSection={<Icon name="pencil" />}
                    onClick={() =>
                      openEditor({
                        query: sandboxQuery,
                        questions: sandboxQuestions,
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
            {sandboxQuery != null && (
              <SandboxQueryPreview
                databaseId={policyTable.db_id}
                query={sandboxQuery}
                snapshotIds={sandboxQuestions.map(({ id }) => id)}
              />
            )}
            {sandboxQuery != null && <SandboxQueryRows query={sandboxQuery} />}
            {sandboxQuery != null && (
              <SandboxSnapshots
                databaseId={policyTable.db_id}
                query={sandboxQuery}
                snapshots={sandboxQuestions}
                onReread={(reread) =>
                  setStaged({
                    ...reread,
                    sourceQuestionId: staged?.sourceQuestionId,
                  })
                }
              />
            )}
          </Stack>
        )}
        {!usesQuery &&
          (hasAttributesOptions || hasValidMappings ? (
            <DataAttributeMappingEditor
              value={attributeRemappings}
              policyTable={policyTable}
              onChange={setAttributeRemappings}
              shouldUseSavedQuestion={false}
              queryCard={null}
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
            queryCard={queryCard}
            policyTable={policyTable}
          />
        )}
      </Stack>

      <Modal.Footer>
        {saveError != null && (
          <Text c="feedback-negative" flex={1}>
            {saveError}
          </Text>
        )}
        <Button onClick={onCancel}>{t`Cancel`}</Button>
        <Button
          variant="filled"
          disabled={!canSave}
          loading={isValidating}
          onClick={save}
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
          questions={editorStart.questions}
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
  queryCard: UnsavedCard | null;
  policyTable: Table | undefined;
}

const PolicySummary = ({
  write,
  queryCard,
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
          queryCard != null
            ? t`rows returned by this sandbox's query`
            : jt`rows in the ${(
                <strong key="table-name">{tc(getName(policyTable))}</strong>
              )} table`
        }
      />
      {Object.entries(write.attribute_remappings ?? {}).map(
        ([attribute, target], index) => (
          <SummaryRow
            key={attribute}
            icon="funnel_outline"
            content={
              index === 0
                ? jt`where ${(
                    <TargetName
                      key="target"
                      queryCard={queryCard}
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
                      queryCard={queryCard}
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
  queryCard: UnsavedCard | null;
  policyTable: Table | undefined;
  target: ParameterTarget;
}

const TargetName = ({ queryCard, policyTable, target }: TargetNameProps) => {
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
          questionId={undefined}
          questionObject={queryCard ?? tableCard}
          includeSensitiveFields
        >
          {({ question }) => {
            if (!question) {
              return null;
            }

            const query = question.query();
            const stageIndex = -1;
            const columns = Lib.filterableColumns(query, stageIndex, {
              includeSensitiveFields: true,
            });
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
