import type { ReactNode } from "react";
import { t } from "ttag";

import { skipToken } from "metabase/api";
import { Link } from "metabase/common/components/Link";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { Center } from "metabase/ui";
import type { DataTestType } from "metabase-types/api";

import { useCanEditDataTests } from "../../hooks/use-can-edit-data-tests";
import { getDataTestTypeDefinition } from "../../test-types";
import type { DataTestByType, DataTestSubjectId } from "../../types";
import {
  DataTestEditor,
  type DataTestParametersEditorProps,
} from "../DataTestEditor";

type DataTestEditPageProps<K extends DataTestType, S> = {
  readonly testType: K;
  readonly subject: S | undefined;
  readonly subjectId: DataTestSubjectId | undefined;
  readonly isNew: boolean;
  readonly test: DataTestByType[K] | undefined;
  readonly isLoading: boolean;
  readonly error: unknown;
  readonly renderBreadcrumbs: (
    subject: S,
    testBreadcrumbs: ReactNode,
  ) => ReactNode;
  readonly renderParameters?: (
    subject: S,
    props: DataTestParametersEditorProps,
  ) => ReactNode;
};

export function DataTestEditPage<K extends DataTestType, S>({
  testType,
  subject,
  subjectId,
  isNew,
  test,
  isLoading: isLoadingPage,
  error: pageError,
  renderBreadcrumbs,
  renderParameters,
}: DataTestEditPageProps<K, S>) {
  const definition = getDataTestTypeDefinition(testType);
  const { getTestUrl } = definition.useTestUrls();
  const {
    canEdit,
    isLoading: isLoadingCanEdit,
    error: canEditError,
  } = useCanEditDataTests(testType, subjectId ?? skipToken);

  const isLoading = isLoadingPage || isLoadingCanEdit;
  const error = pageError ?? canEditError;
  const editedTest = isNew ? undefined : test;
  const isLoaded =
    subject !== undefined &&
    subjectId !== undefined &&
    (isNew || editedTest !== undefined);

  if (!isLoaded || isLoading || error != null) {
    return (
      <Center h="100%">
        <LoadingAndErrorWrapper
          loading={isLoading}
          error={error ?? (isLoading ? undefined : t`Not found.`)}
        />
      </Center>
    );
  }

  if (!canEdit) {
    return (
      <Center h="100%">
        <LoadingAndErrorWrapper
          loading={false}
          error={t`You don't have permission to edit tests here.`}
        />
      </Center>
    );
  }

  return (
    <PageContainer data-testid={`${testType}-test-editor`}>
      <DataTestEditor
        key={editedTest?.id ?? "new"}
        testType={testType}
        subjectId={subjectId}
        test={editedTest}
        breadcrumbs={renderBreadcrumbs(
          subject,
          editedTest === undefined
            ? t`New test`
            : [
                <Link key="test" to={getTestUrl(editedTest)}>
                  {editedTest.name}
                </Link>,
                <span key="edit">{t`Edit`}</span>,
              ],
        )}
        renderParameters={
          renderParameters !== undefined
            ? (props) => renderParameters(subject, props)
            : undefined
        }
      />
    </PageContainer>
  );
}
