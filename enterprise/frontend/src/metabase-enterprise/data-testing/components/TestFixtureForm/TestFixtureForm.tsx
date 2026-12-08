import { type ReactNode, useState } from "react";
import { t } from "ttag";
import _ from "underscore";

import { LeaveRouteConfirmModal } from "metabase/common/components/LeaveConfirmModal";
import {
  PaneHeader,
  PaneHeaderActions,
  PaneHeaderInput,
} from "metabase/common/data-studio/components/PaneHeader";
import type { CreateTestFixtureRequest } from "metabase-types/api";

import {
  TestFixtureEditor,
  type TestFixtureEditorMode,
  type TestFixtureValues,
  getDraftError,
  getFixtureDraft,
  getFixtureValues,
} from "../TestFixtureEditor";

type TestFixtureFormProps = {
  initialName: string;
  initialValues: TestFixtureValues;
  namePlaceholder: string;
  breadcrumbs: ReactNode;
  isSaving: boolean;
  isSaved?: boolean;
  onSave: (
    request: CreateTestFixtureRequest,
    editorMode: TestFixtureEditorMode,
  ) => void;
  onCancel: () => void;
};

export function TestFixtureForm({
  initialName,
  initialValues,
  namePlaceholder,
  breadcrumbs,
  isSaving,
  isSaved = false,
  onSave,
  onCancel,
}: TestFixtureFormProps) {
  const [name, setName] = useState(initialName);
  const [initialDraft] = useState(() => getFixtureDraft(initialValues));
  const [draft, setDraft] = useState(initialDraft);
  const [editorMode, setEditorMode] = useState<TestFixtureEditorMode>("table");
  const [textError, setTextError] = useState<string>();

  const nameError =
    name.trim() === "" ? t`Give the test fixture a name.` : undefined;
  const errorMessage = nameError ?? textError ?? getDraftError(draft);
  const isDirty = name !== initialName || !_.isEqual(draft, initialDraft);

  const handleSave = () =>
    onSave({ name: name.trim(), ...getFixtureValues(draft) }, editorMode);

  return (
    <>
      <PaneHeader
        title={
          <PaneHeaderInput
            initialValue={initialName}
            placeholder={namePlaceholder}
            onContentChange={setName}
          />
        }
        icon="table2"
        breadcrumbs={breadcrumbs}
        actions={
          <PaneHeaderActions
            errorMessage={errorMessage}
            isValid={errorMessage === undefined}
            isDirty
            isSaving={isSaving}
            alwaysVisible
            onSave={handleSave}
            onCancel={onCancel}
          />
        }
      />
      <TestFixtureEditor
        draft={draft}
        mode={editorMode}
        textError={textError}
        onChange={setDraft}
        onModeChange={setEditorMode}
        onTextErrorChange={setTextError}
      />
      <LeaveRouteConfirmModal isEnabled={isDirty && !isSaving && !isSaved} />
    </>
  );
}
