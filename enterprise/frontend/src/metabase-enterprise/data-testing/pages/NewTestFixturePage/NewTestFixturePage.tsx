import { useEffect, useState } from "react";
import { t } from "ttag";

import { getErrorMessage } from "metabase/api/utils";
import { Unauthorized } from "metabase/common/components/ErrorPages";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { useMetadataToasts } from "metabase/common/hooks";
import { getIsCurrentWorktreeReadOnly } from "metabase/common/remote-sync/selectors";
import { usePageTitle } from "metabase/hooks/use-page-title";
import { useSelector } from "metabase/redux";
import { useNavigate } from "metabase/router";
import * as Urls from "metabase/urls";
import { useCreateTestFixtureMutation } from "metabase-enterprise/api";
import type {
  CreateTestFixtureRequest,
  TestFixtureId,
} from "metabase-types/api";

import { trackTestFixtureCreated } from "../../analytics";
import { TestFixtureBreadcrumbs } from "../../components/TestFixtureBreadcrumbs";
import type {
  TestFixtureEditorMode,
  TestFixtureValues,
} from "../../components/TestFixtureEditor";
import { TestFixtureForm } from "../../components/TestFixtureForm";

const INITIAL_VALUES: TestFixtureValues = {
  columns: [{ name: "id", cast_type: "integer" }],
  rows: [{ id: 1 }],
};

export function NewTestFixturePage() {
  usePageTitle(t`New test fixture`);
  const navigate = useNavigate();
  const { sendErrorToast } = useMetadataToasts();
  const isRemoteSyncReadOnly = useSelector(getIsCurrentWorktreeReadOnly);
  const [createdFixtureId, setCreatedFixtureId] = useState<TestFixtureId>();
  const [createTestFixture, { isLoading: isSaving }] =
    useCreateTestFixtureMutation();

  useEffect(() => {
    if (createdFixtureId !== undefined) {
      navigate(Urls.dataStudioTestFixture(createdFixtureId));
    }
  }, [createdFixtureId, navigate]);

  const handleSave = async (
    request: CreateTestFixtureRequest,
    editorMode: TestFixtureEditorMode,
  ) => {
    const { data: fixture, error } = await createTestFixture(request);
    trackTestFixtureCreated({
      fixtureId: fixture?.id ?? null,
      editorMode,
      result: fixture !== undefined ? "success" : "failure",
    });
    if (fixture !== undefined) {
      setCreatedFixtureId(fixture.id);
    } else {
      sendErrorToast(
        getErrorMessage(error, t`Failed to create the test fixture`),
      );
    }
  };

  if (isRemoteSyncReadOnly) {
    return <Unauthorized />;
  }

  return (
    <PageContainer data-testid="new-test-fixture-page">
      <TestFixtureForm
        initialName=""
        initialValues={INITIAL_VALUES}
        namePlaceholder={t`New test fixture`}
        breadcrumbs={
          <TestFixtureBreadcrumbs>{t`New test fixture`}</TestFixtureBreadcrumbs>
        }
        isSaving={isSaving}
        isSaved={createdFixtureId !== undefined}
        onSave={handleSave}
        onCancel={() => navigate(Urls.dataStudioTestFixtures())}
      />
    </PageContainer>
  );
}
