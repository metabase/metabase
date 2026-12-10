import { type ReactNode, useEffect, useRef, useState } from "react";
import { t } from "ttag";
import _ from "underscore";

import { getErrorMessage } from "metabase/api/utils";
import { LeaveRouteConfirmModal } from "metabase/common/components/LeaveConfirmModal";
import {
  PaneHeader,
  PaneHeaderActions,
  PanelHeaderTitle,
} from "metabase/common/data-studio/components/PaneHeader";
import { useMetadataToasts } from "metabase/common/hooks";
import { useNavigate } from "metabase/router";
import {
  Alert,
  Box,
  Card,
  Icon,
  Stack,
  TextInput,
  Textarea,
} from "metabase/ui";
import type { ActionTestParameters, DataTestType } from "metabase-types/api";

import { trackDataTestSaved } from "../../analytics";
import { getDataTestTypeDefinition } from "../../test-types";
import type { DataTestByType, DataTestSubjectId } from "../../types";
import { DataTestSection } from "../DataTestSection";

import { DataTestChecksEditor } from "./DataTestChecksEditor";
import { DataTestInputsEditor } from "./DataTestInputsEditor";
import { DataTestNowField } from "./DataTestNowField";
import {
  type DataTestDraft,
  getDataTestDraft,
  getDataTestDraftError,
  getDataTestValues,
} from "./drafts";

export type DataTestParametersEditorProps = {
  parameters: ActionTestParameters;
  onChange: (parameters: ActionTestParameters) => void;
};

type DataTestEditorProps<K extends DataTestType> = {
  testType: K;
  subjectId: DataTestSubjectId;
  test?: DataTestByType[K];
  breadcrumbs: ReactNode;
  renderParameters?: (props: DataTestParametersEditorProps) => ReactNode;
};

export function DataTestEditor<K extends DataTestType>({
  testType,
  subjectId,
  test,
  breadcrumbs,
  renderParameters,
}: DataTestEditorProps<K>) {
  const definition = getDataTestTypeDefinition(testType);
  const { editor } = definition;
  const navigate = useNavigate();
  const { getTestUrl, getTestListUrl } = definition.useTestUrls();
  const { sendSuccessToast } = useMetadataToasts();
  const [createTest, { isLoading: isCreating }] =
    definition.useCreateTestMutation();
  const [updateTest, { isLoading: isUpdating }] =
    definition.useUpdateTestMutation();
  const [initialDraft] = useState(() => getDataTestDraft(test, editor));
  const [draft, setDraft] = useState(initialDraft);
  const [saveError, setSaveError] = useState<string>();
  const [savedTestUrl, setSavedTestUrl] = useState<string>();
  const errorRef = useRef<HTMLDivElement>(null);

  const isNew = test === undefined;
  const isSaving = isCreating || isUpdating;
  const isDirty = !_.isEqual(draft, initialDraft);
  const draftError = getDataTestDraftError(draft);

  useEffect(() => {
    if (savedTestUrl !== undefined) {
      navigate(savedTestUrl);
    }
  }, [savedTestUrl, navigate]);

  useEffect(() => {
    if (saveError !== undefined) {
      errorRef.current?.scrollIntoView({ block: "center" });
    }
  }, [saveError]);

  const updateDraft = (changes: Partial<DataTestDraft>) =>
    setDraft((current) => ({ ...current, ...changes }));

  const handleSave = async () => {
    const values = getDataTestValues(draft, editor);
    const { data: savedTest, error } = isNew
      ? await createTest(subjectId, values)
      : await updateTest(test.id, values);
    trackDataTestSaved({
      testType,
      testId: savedTest?.id ?? test?.id ?? null,
      isNew,
      result: savedTest !== undefined ? "success" : "failure",
    });
    if (savedTest === undefined) {
      setSaveError(getErrorMessage(error, t`Failed to save the test`));
      return;
    }
    setSaveError(undefined);
    sendSuccessToast(isNew ? t`Test created` : t`Test saved`);
    setSavedTestUrl(getTestUrl(savedTest));
  };

  const handleCancel = () =>
    navigate(isNew ? getTestListUrl(subjectId) : getTestUrl(test));

  return (
    <>
      <PaneHeader
        title={
          <PanelHeaderTitle>
            {isNew ? t`New test` : t`Edit ${test.name}`}
          </PanelHeaderTitle>
        }
        icon="test_tube"
        breadcrumbs={breadcrumbs}
        actions={
          <PaneHeaderActions
            errorMessage={draftError}
            isValid={draftError === undefined}
            isDirty={isNew || isDirty}
            isSaving={isSaving}
            alwaysVisible
            onSave={handleSave}
            onCancel={handleCancel}
          />
        }
        data-testid="data-test-editor-header"
      />
      <Stack gap="xl" maw={1200} data-testid="data-test-editor">
        {saveError !== undefined && (
          <Box ref={errorRef}>
            <Alert
              color="error"
              icon={<Icon name="warning" />}
              title={t`The test wasn't saved`}
              withCloseButton
              onClose={() => setSaveError(undefined)}
            >
              {saveError}
            </Alert>
          </Box>
        )}
        <Card withBorder px="lg" py="md">
          <Stack gap="md">
            <TextInput
              label={t`Name`}
              placeholder={t`Keeps only paid orders`}
              value={draft.name}
              onChange={(event) => updateDraft({ name: event.target.value })}
            />
            <Textarea
              label={t`Description`}
              placeholder={t`What this test checks`}
              autosize
              minRows={2}
              value={draft.description}
              onChange={(event) =>
                updateDraft({ description: event.target.value })
              }
            />
          </Stack>
        </Card>
        {editor.getNowDescription !== null && (
          <DataTestSection
            label={t`Current time`}
            description={editor.getNowDescription()}
          >
            <DataTestNowField
              now={draft.now}
              onChange={(now) => updateDraft({ now })}
            />
          </DataTestSection>
        )}
        {editor.hasParameters &&
          renderParameters?.({
            parameters: draft.parameters,
            onChange: (parameters) => updateDraft({ parameters }),
          })}
        <DataTestInputsEditor
          description={editor.getInputsDescription()}
          inputs={draft.inputs}
          onChange={(inputs) => updateDraft({ inputs })}
        />
        <DataTestChecksEditor
          options={editor}
          checks={draft.checks}
          onChange={(checks) => updateDraft({ checks })}
        />
      </Stack>
      <LeaveRouteConfirmModal
        isEnabled={isDirty && !isSaving && savedTestUrl === undefined}
      />
    </>
  );
}
