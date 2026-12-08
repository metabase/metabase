import { useState } from "react";
import { t } from "ttag";

import { getErrorMessage } from "metabase/api/utils";
import { Unauthorized } from "metabase/common/components/ErrorPages";
import { Link } from "metabase/common/components/Link";
import { DataStudioBreadcrumbs } from "metabase/common/data-studio/components/DataStudioBreadcrumbs";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import {
  PaneHeader,
  PaneHeaderActions,
  PaneHeaderInput,
} from "metabase/common/data-studio/components/PaneHeader";
import { useToast } from "metabase/common/hooks";
import { getIsCurrentWorktreeReadOnly } from "metabase/common/remote-sync/selectors";
import { usePageTitle } from "metabase/hooks/use-page-title";
import { useSelector } from "metabase/redux";
import { useNavigate } from "metabase/router";
import * as Urls from "metabase/urls";
import { useCreateTestFixtureMutation } from "metabase-enterprise/api";

import {
  type TestFixtureDraft,
  TestFixtureEditor,
  getDraftError,
} from "../../components/TestFixtureEditor";

const INITIAL_DRAFT: TestFixtureDraft = {
  columns: [{ name: "id", cast_type: "integer" }],
  rows: [{ id: 1 }],
};

export function NewTestFixturePage() {
  usePageTitle(t`New test fixture`);
  const navigate = useNavigate();
  const [sendToast] = useToast();
  const isRemoteSyncReadOnly = useSelector(getIsCurrentWorktreeReadOnly);
  const [name, setName] = useState("");
  const [draft, setDraft] = useState(INITIAL_DRAFT);
  const [createTestFixture, { isLoading: isSaving }] =
    useCreateTestFixtureMutation();

  const nameError =
    name.trim() === "" ? t`Give the test fixture a name.` : undefined;
  const errorMessage = nameError ?? getDraftError(draft);

  const handleSave = async () => {
    const { data: fixture, error } = await createTestFixture({
      name: name.trim(),
      ...draft,
    });
    if (fixture !== undefined) {
      navigate(Urls.dataStudioTestFixture(fixture.id));
    } else {
      sendToast({
        message: getErrorMessage(error, t`Failed to create the test fixture`),
        variant: "negative",
      });
    }
  };

  if (isRemoteSyncReadOnly) {
    return <Unauthorized />;
  }

  return (
    <PageContainer data-testid="new-test-fixture-page">
      <PaneHeader
        title={
          <PaneHeaderInput
            initialValue={name}
            placeholder={t`New test fixture`}
            onContentChange={setName}
          />
        }
        icon="table2"
        breadcrumbs={
          <DataStudioBreadcrumbs>
            <Link to={Urls.dataStudioTestFixtures()}>{t`Test fixtures`}</Link>
            {t`New test fixture`}
          </DataStudioBreadcrumbs>
        }
        actions={
          <PaneHeaderActions
            errorMessage={errorMessage}
            isValid={errorMessage === undefined}
            isDirty
            isSaving={isSaving}
            alwaysVisible
            onSave={handleSave}
            onCancel={() => navigate(Urls.dataStudioTestFixtures())}
          />
        }
      />
      <TestFixtureEditor draft={draft} onChange={setDraft} />
    </PageContainer>
  );
}
