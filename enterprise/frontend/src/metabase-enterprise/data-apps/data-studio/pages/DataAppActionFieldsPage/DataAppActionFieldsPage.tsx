import { NotFound } from "metabase/common/components/ErrorPages";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import {
  ImplicitActionFieldsContent,
  QueryActionFieldsContent,
} from "metabase/data-studio/actions/components/ActionFieldsContent";
import { canEditActionQuery } from "metabase/data-studio/actions/utils";
import { useParams } from "metabase/router";
import { Center } from "metabase/ui";
import * as Urls from "metabase/urls";
import { isHttpAction } from "metabase-types/guards";

import { DataAppActionHeader } from "../../components/DataAppActionHeader";
import { useRouteDataAppAction } from "../../hooks/use-route-data-app-action";

export function DataAppActionFieldsPage() {
  const { fieldId } = useParams<{ fieldId?: string }>();
  const { app, action, databases, isLoading, error } = useRouteDataAppAction();

  if (isLoading || error != null || app == null || action == null) {
    return (
      <Center h="100%">
        <LoadingAndErrorWrapper loading={isLoading} error={error} />
      </Center>
    );
  }

  if (isHttpAction(action)) {
    return <NotFound />;
  }

  return (
    <PageContainer data-testid="data-app-action-fields" gap="lg" px={0} pb={0}>
      <DataAppActionHeader app={app} action={action} px="3.5rem" />
      {action.type === "implicit" ? (
        <ImplicitActionFieldsContent
          action={action}
          fieldId={fieldId}
          getFieldsUrl={(fieldId) =>
            Urls.dataStudioDataAppActionFields(app.slug, action.id, fieldId)
          }
        />
      ) : (
        <QueryActionFieldsContent
          action={action}
          fieldId={fieldId}
          canChangeFieldType={canEditActionQuery(action, databases)}
          getFieldsUrl={(fieldId) =>
            Urls.dataStudioDataAppActionFields(app.slug, action.id, fieldId)
          }
        />
      )}
    </PageContainer>
  );
}
