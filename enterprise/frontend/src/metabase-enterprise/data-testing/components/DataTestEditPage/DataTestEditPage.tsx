import type { ReactNode } from "react";
import { t } from "ttag";

import { skipToken } from "metabase/api";
import { Link } from "metabase/common/components/Link";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { Center } from "metabase/ui";
import type { DataTestType } from "metabase-types/api";

import { useCanEditDataTests } from "../../hooks/use-can-edit-data-tests";
import { useRouteDataTestEdit } from "../../hooks/use-route-data-test-edit";
import { getDataTestTypeDefinition } from "../../test-types";
import type { DataTestSubjectId } from "../../types";
import {
  DataTestEditor,
  type DataTestParametersEditorProps,
} from "../DataTestEditor";

type DataTestEditPageProps<K extends DataTestType, S> = {
  readonly testType: K;
  readonly subject: S | undefined;
  readonly subjectId: DataTestSubjectId | undefined;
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
  isLoading: isLoadingSubject,
  error: subjectError,
  renderBreadcrumbs,
  renderParameters,
}: DataTestEditPageProps<K, S>) {
  const definition = getDataTestTypeDefinition(testType);
  const { getTestUrl } = definition.useTestUrls();
  const {
    isNew,
    test,
    isLoading: isLoadingTest,
    error: testError,
  } = useRouteDataTestEdit(testType, subjectId);
  const {
    canEdit,
    isLoading: isLoadingCanEdit,
    error: canEditError,
  } = useCanEditDataTests(testType, subjectId ?? skipToken);

  const isLoading = isLoadingSubject || isLoadingTest || isLoadingCanEdit;
  const error = subjectError ?? testError ?? canEditError;
  const isLoaded =
    subject !== undefined &&
    subjectId !== undefined &&
    (isNew || test !== undefined);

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
          error={t`You can't edit tests here.`}
        />
      </Center>
    );
  }

  return (
    <PageContainer data-testid={`${testType}-test-editor`}>
      <DataTestEditor
        key={test?.id ?? "new"}
        testType={testType}
        subjectId={subjectId}
        test={test}
        breadcrumbs={renderBreadcrumbs(
          subject,
          test === undefined
            ? t`New test`
            : [
                <Link key="test" to={getTestUrl(test)}>
                  {test.name}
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
