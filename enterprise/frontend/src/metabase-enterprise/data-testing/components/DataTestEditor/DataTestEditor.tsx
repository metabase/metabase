import { type ReactNode, useEffect, useRef, useState } from "react";
import { t } from "ttag";
import _ from "underscore";

import { EditableText } from "metabase/common/components/EditableText";
import { LeaveRouteConfirmModal } from "metabase/common/components/LeaveConfirmModal";
import {
  PaneHeader,
  PaneHeaderActions,
  PaneHeaderInput,
} from "metabase/common/data-studio/components/PaneHeader";
import { useNavigate } from "metabase/router";
import { Alert, Box, Icon, Stack } from "metabase/ui";
import type { ActionTestParameters, DataTestType } from "metabase-types/api";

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
} from "./drafts";
import { useDataTestSave } from "./use-data-test-save";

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
  const { saveTest, saveError, clearSaveError, isSaving, isSaved } =
    useDataTestSave({ testType, subjectId, test });
  const [initialDraft] = useState(() => getDataTestDraft(test, editor));
  const [draft, setDraft] = useState(initialDraft);

  const isNew = test === undefined;
  const isDirty = !_.isEqual(draft, initialDraft);
  const draftError = getDataTestDraftError(draft);

  const updateDraft = (changes: Partial<DataTestDraft>) =>
    setDraft((current) => ({ ...current, ...changes }));

  const handleCancel = () =>
    navigate(isNew ? getTestListUrl(subjectId) : getTestUrl(test));

  return (
    <>
      <PaneHeader
        title={
          <PaneHeaderInput
            initialValue={draft.name}
            placeholder={t`New test`}
            isOptional={isNew}
            data-testid="data-test-name-input"
            onContentChange={(name) => updateDraft({ name })}
          />
        }
        tabs={
          <EditableText
            initialValue={draft.description}
            placeholder={t`Add a description`}
            isMultiline
            isOptional
            p={0}
            c="text-secondary"
            data-testid="data-test-description-input"
            onContentChange={(description) => updateDraft({ description })}
          />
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
            onSave={() => saveTest(draft)}
            onCancel={handleCancel}
          />
        }
        data-testid="data-test-editor-header"
      />
      <Stack gap="xl" maw={1200} data-testid="data-test-editor">
        {saveError !== undefined && (
          <DataTestSaveError message={saveError} onClose={clearSaveError} />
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
        {editor.getNowNote !== null && (
          <DataTestSection
            label={t`Current time`}
            description={t`Fix the current time so relative dates, such as "last 30 days", give the same result on every run.`}
          >
            <DataTestNowField
              now={draft.now}
              note={editor.getNowNote()}
              onChange={(now) => updateDraft({ now })}
            />
          </DataTestSection>
        )}
      </Stack>
      <LeaveRouteConfirmModal isEnabled={isDirty && !isSaving && !isSaved} />
    </>
  );
}

function DataTestSaveError({
  message,
  onClose,
}: {
  message: string;
  onClose: () => void;
}) {
  const ref = useRef<HTMLDivElement>(null);

  useEffect(() => {
    ref.current?.scrollIntoView({ block: "center" });
  }, [message]);

  return (
    <Box ref={ref}>
      <Alert
        color="error"
        icon={<Icon name="warning" />}
        title={t`The test wasn't saved`}
        withCloseButton
        onClose={onClose}
      >
        {message}
      </Alert>
    </Box>
  );
}
