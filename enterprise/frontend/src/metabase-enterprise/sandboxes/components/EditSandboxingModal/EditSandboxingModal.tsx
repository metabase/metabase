import cx from "classnames";
import { useId, useMemo, useState } from "react";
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
import {
  CardMetadataOverridesContext,
  useMetadataProvider,
} from "metabase/metadata-store";
import { QuestionLoader } from "metabase/questions/components/QuestionLoader";
import {
  Alert,
  Button,
  Center,
  Code,
  Group,
  Icon,
  Loader,
  Menu,
  Modal,
  Radio,
  Stack,
  Text,
  Title,
} from "metabase/ui";
import { getName } from "metabase/utils/name";
import { useMissingRemappingTargets } from "metabase-enterprise/sandboxes/hooks/use-missing-remapping-targets";
import { useShownSandboxQuery } from "metabase-enterprise/sandboxes/hooks/use-shown-sandbox-query";
import { useTableCard } from "metabase-enterprise/sandboxes/hooks/use-table-card";
import type {
  AttributeRemappingsDraft,
  SandboxDraft,
  SandboxQueryDraft,
} from "metabase-enterprise/sandboxes/types";
import {
  EMPTY_REMAPPINGS,
  getColumnRemappings,
  getNewNativeSandboxQuery,
  getReachedQuestions,
  getSandboxQueryCard,
  setsSandboxQuery,
} from "metabase-enterprise/sandboxes/utils";
import * as Lib from "metabase-lib";
import type {
  CardId,
  DatabaseId,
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
  isStructuredDimensionTarget,
  isTemplateTagTarget,
} from "metabase-types/guards";

import {
  AttributeOptionsEmptyState,
  DataAttributeMappingEditor,
} from "../AttributeMappingEditor";
import {
  SandboxQueryEditor,
  type SandboxQueryEditorResult,
} from "../SandboxQueryEditor";
import { SandboxQueryPreview } from "../SandboxQueryPreview";
import { SandboxSnapshots } from "../SandboxSnapshots";

import { SandboxUpgradeFailureAlert } from "./SandboxUpgradeFailureAlert";

type PolicyMode = "column" | "query";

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
  const isColumnDraft = draft?.write.query === null;
  const [queryRemappings, setQueryRemappings] =
    useState<AttributeRemappingsDraft>(
      () =>
        (isColumnDraft ? undefined : draft?.write.attribute_remappings) ??
        policy?.attribute_remappings ??
        EMPTY_REMAPPINGS,
    );
  // The column filter has remappings of its own once they are edited, so that those of the query are still there when
  // the admin goes back to it. Until then they are those of the query that target a column.
  const [editedColumnRemappings, setEditedColumnRemappings] =
    useState<AttributeRemappingsDraft | null>(() =>
      isColumnDraft ? (draft.write.attribute_remappings ?? null) : null,
    );
  const [editorStart, setEditorStart] = useState<EditorStart | null>(null);
  const usesQuery = mode === "query";
  const attributeRemappings = usesQuery
    ? queryRemappings
    : (editedColumnRemappings ?? getColumnRemappings(queryRemappings));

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
        setQueryRemappings(EMPTY_REMAPPINGS);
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

  const { data: policyTable, isFetching: loadingTable } = useGetTableQuery({
    id: write.table_id,
  });

  const hasSavedQuestionSandboxingFeature = policyTable?.db?.features?.includes(
    "saved-question-sandboxing",
  );

  const metadataProvider = useMetadataProvider(policyTable?.db_id ?? null);
  const snapshotIds = useMemo(
    () => sandboxQuestions.map(({ id }) => id),
    [sandboxQuestions],
  );
  const shown = useShownSandboxQuery(sandboxQuery, snapshotIds);
  const shownQueryCard = useMemo(
    () => (shown.query != null ? getSandboxQueryCard(shown.query) : null),
    [shown.query],
  );
  const isShownQueryLoading =
    sandboxQuery != null && shown.query == null && shown.error == null;
  const missingTargets = useMissingRemappingTargets(
    sandboxQuery != null ? queryRemappings : EMPTY_REMAPPINGS,
    shownQueryCard,
    shown.cards,
  );

  // A staged draft can always be saved again, also with the values the sandbox has stored, which undoes it.
  const canSave =
    isValid &&
    !isCopying &&
    missingTargets.hasEveryTarget &&
    (policy == null ||
      draft != null ||
      setsSandboxQuery(write) ||
      !_.isEqual(policy.attribute_remappings, write.attribute_remappings));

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
    setQueryRemappings(remappings);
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
          <>
            <SandboxQuerySection
              databaseId={policyTable.db_id}
              sandboxQuery={sandboxQuery}
              snapshotIds={snapshotIds}
              canStartNotebookQuery={tableCard != null}
              isCopying={isCopying}
              onEditQuery={() =>
                sandboxQuery != null &&
                openEditor({
                  query: sandboxQuery,
                  questions: sandboxQuestions,
                  remappings: attributeRemappings,
                  isNew: false,
                })
              }
              onStartNotebookQuery={() =>
                tableCard != null && openNewQueryEditor(tableCard.dataset_query)
              }
              onStartNativeQuery={() =>
                openNewQueryEditor(
                  getNewNativeSandboxQuery(policyTable.db_id, metadataProvider),
                )
              }
              onOpenQuestionPicker={openPicker}
            />
            {(sandboxQuery != null || (isUnrepaired && hasValidMappings)) && (
              <CardMetadataOverridesContext.Provider value={shown.cards}>
                <SandboxAttributeRemappings
                  remappings={write.attribute_remappings ?? {}}
                  card={sandboxQuery != null ? shownQueryCard : tableCard}
                  isLoading={isShownQueryLoading}
                  attributesWithoutTarget={missingTargets.attributes}
                />
              </CardMetadataOverridesContext.Provider>
            )}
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
          </>
        )}
        {!usesQuery &&
          (hasAttributesOptions || hasValidMappings ? (
            <DataAttributeMappingEditor
              value={attributeRemappings}
              policyTable={policyTable}
              onChange={setEditedColumnRemappings}
              shouldUseSavedQuestion={false}
              queryCard={null}
              attributesOptions={remainingAttributesOptions}
            />
          ) : (
            <AttributeOptionsEmptyState
              title={t`For this option to work, your users need to have some attributes`}
            />
          ))}
        {!usesQuery && isValid && (
          <PolicySummary
            write={write}
            policyTable={policyTable}
            tableCard={tableCard}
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

interface SandboxQuerySectionProps {
  databaseId: DatabaseId;
  sandboxQuery: DatasetQuery | null;
  snapshotIds: CardId[];
  canStartNotebookQuery: boolean;
  isCopying: boolean;
  onEditQuery: () => void;
  onStartNotebookQuery: () => void;
  onStartNativeQuery: () => void;
  onOpenQuestionPicker: () => void;
}

const SandboxQuerySection = ({
  databaseId,
  sandboxQuery,
  snapshotIds,
  canStartNotebookQuery,
  isCopying,
  onEditQuery,
  onStartNotebookQuery,
  onStartNativeQuery,
  onOpenQuestionPicker,
}: SandboxQuerySectionProps) => {
  const headingId = useId();

  return (
    <Stack component="section" gap="sm" aria-labelledby={headingId}>
      <Group justify="space-between">
        <Title order={4} id={headingId}>
          {t`Sandbox query`}
        </Title>
        <Group gap="sm">
          {sandboxQuery != null && (
            <Button
              size="compact-sm"
              leftSection={<Icon name="pencil" />}
              onClick={onEditQuery}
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
                disabled={!canStartNotebookQuery}
                onClick={onStartNotebookQuery}
              >
                {t`Use the notebook editor`}
              </Menu.Item>
              <Menu.Item
                leftSection={<Icon name="sql" />}
                onClick={onStartNativeQuery}
              >
                {t`Use a native query`}
              </Menu.Item>
              <Menu.Item
                leftSection={<Icon name="copy" />}
                onClick={onOpenQuestionPicker}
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
          databaseId={databaseId}
          query={sandboxQuery}
          snapshotIds={snapshotIds}
        />
      )}
    </Stack>
  );
};

interface SandboxAttributeRemappingsProps {
  remappings: GroupTableAccessPolicy["attribute_remappings"];
  card: UnsavedCard | null;
  isLoading?: boolean;
  /** The attributes whose target the query lacks. */
  attributesWithoutTarget: UserAttributeKey[];
}

const SandboxAttributeRemappings = ({
  remappings,
  card,
  isLoading = false,
  attributesWithoutTarget,
}: SandboxAttributeRemappingsProps) => {
  const headingId = useId();
  const entries = Object.entries(remappings);
  const missingAttributes = attributesWithoutTarget.join(", ");

  return (
    <Stack component="section" gap="xs" aria-labelledby={headingId}>
      <Title order={4} id={headingId}>
        {t`Attribute remappings`}
      </Title>
      {entries.length === 0 ? (
        <Text size="sm" c="text-secondary">
          {t`None`}
        </Text>
      ) : (
        <Stack gap="xs" role="list">
          {entries.map(([attribute, target]) => (
            <Group
              key={attribute}
              gap="xs"
              align="center"
              wrap="nowrap"
              role="listitem"
            >
              <Icon name="funnel_outline" color="text-secondary" />
              <Text size="sm">
                <TargetName card={card} target={target} isLoading={isLoading} />
                {" = "}
                <Code>{attribute}</Code>
              </Text>
            </Group>
          ))}
        </Stack>
      )}
      {missingAttributes !== "" && (
        <Alert color="error" icon={<Icon name="warning" />}>
          {t`The query has no match for the target of: ${missingAttributes}. Before you save, choose “Edit query” and pick another target or remove the remapping.`}
        </Alert>
      )}
    </Stack>
  );
};

interface PolicySummaryProps {
  write: GroupTableAccessPolicyWrite;
  policyTable: Table | undefined;
  tableCard: UnsavedCard | null;
}

const PolicySummary = ({
  write,
  policyTable,
  tableCard,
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
        content={jt`rows in the ${(
          <strong key="table-name">{tc(getName(policyTable))}</strong>
        )} table`}
      />
      {Object.entries(write.attribute_remappings ?? {}).map(
        ([attribute, target], index) => (
          <SummaryRow
            key={attribute}
            icon="funnel_outline"
            content={
              index === 0
                ? jt`where ${(
                    <TargetName key="target" card={tableCard} target={target} />
                  )} equals ${(
                    <span key="attr" className={CS.textCode}>
                      {attribute}
                    </span>
                  )}`
                : jt`and ${(
                    <TargetName key="target" card={tableCard} target={target} />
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

const resolveTargetStageIndex = (
  stageCount: number,
  targetStageNumber: number | undefined,
): number | null => {
  if (targetStageNumber == null) {
    return stageCount > 0 ? stageCount - 1 : null;
  }
  const index =
    targetStageNumber < 0 ? stageCount + targetStageNumber : targetStageNumber;
  return index >= 0 && index < stageCount ? index : null;
};

interface TargetNameProps {
  card: UnsavedCard | null;
  target: ParameterTarget;
  isLoading?: boolean;
}

const TargetName = ({ card, target, isLoading = false }: TargetNameProps) => {
  if (Array.isArray(target)) {
    if (isTemplateTagTarget(target)) {
      return (
        <span>
          {c(
            "{0} is a name of a variable being used by row and column security",
          ).jt`${<strong key="strong">{target[1][1]}</strong>} variable`}
        </span>
      );
    } else if (target[0] === "dimension") {
      if (isLoading) {
        return <Text span c="text-secondary">{t`Loading…`}</Text>;
      }
      if (card == null) {
        return <Text span c="text-secondary">{t`Unknown field`}</Text>;
      }

      const fieldRef = target[1];
      const targetStageNumber = isStructuredDimensionTarget(target)
        ? target[2]?.["stage-number"]
        : undefined;

      return (
        <QuestionLoader
          questionHash={undefined}
          questionId={undefined}
          questionObject={card}
          includeSensitiveFields
        >
          {({ question, loading }) => {
            if (loading) {
              return <Text span c="text-secondary">{t`Loading…`}</Text>;
            }
            if (!question) {
              return <Text span c="text-secondary">{t`Unknown field`}</Text>;
            }

            const rawQuery = question.query();
            if (Lib.queryDisplayInfo(rawQuery).isNative) {
              return <Text span c="text-secondary">{t`Unknown field`}</Text>;
            }

            const query = Lib.ensureFilterStage(rawQuery);
            const stageIndex = resolveTargetStageIndex(
              Lib.stageCount(query),
              targetStageNumber,
            );
            if (stageIndex == null) {
              return <Text span c="text-secondary">{t`Unknown field`}</Text>;
            }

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
              return <Text span c="text-secondary">{t`Unknown field`}</Text>;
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
