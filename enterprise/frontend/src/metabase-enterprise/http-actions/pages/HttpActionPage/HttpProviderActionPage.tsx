import { useFormikContext } from "formik";
import { useMemo, useState } from "react";
import { match } from "ts-pattern";
import { t } from "ttag";
import _ from "underscore";

import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { TitleSection } from "metabase/common/data-studio/components/TitleSection";
import { FormProvider } from "metabase/forms";
import { usePageTitle } from "metabase/hooks/use-page-title";
import { useSelector } from "metabase/redux";
import { Navigate } from "metabase/router";
import { getApplicationName } from "metabase/selectors/whitelabel";
import { Alert, Card, Center, Code, Icon, Stack, Text } from "metabase/ui";
import { useListActionProvidersQuery } from "metabase-enterprise/api";
import type { DataApp, HttpProviderAction } from "metabase-types/api";

import { HttpActionFormFields } from "../../components/HttpActionForm";
import {
  HttpActionTestPanel,
  type HttpActionTestState,
  type HttpActionTestTarget,
} from "../../components/HttpActionTestPanel";
import {
  TemplateActionDefinition,
  type TemplateActionFormValues,
  isActionCaching,
  narrowParameter,
  useTemplateActionForm,
} from "../../components/TemplateActionDefinition";
import { findProviderTemplate, getEffectiveFailureWhen } from "../../utils";

import {
  HttpActionPageFrame,
  useHttpActionAccess,
} from "./HttpActionPageFrame";
import { HttpActionUsedBy } from "./HttpActionUsedBy";
import {
  type HttpActionPageTab,
  getHttpActionPageTab,
  getHttpActionPageTabUrl,
} from "./tabs";

const NEW_ACTION_TABS: HttpActionPageTab[] = ["definition", "test"];
const SAVED_ACTION_TABS: HttpActionPageTab[] = [...NEW_ACTION_TABS, "used-by"];

type HttpProviderActionPageProps = {
  /** Undefined for a new action. */
  action: HttpProviderAction | undefined;
  /** The template, `provider/template`: the action's, or the one a new action starts from. */
  templateRef: string;
  apps: DataApp[];
  tabSegment: string | undefined;
};

/** The page of an action of type `http_action_provider`, which edits its config, bindings and narrowing. */
export function HttpProviderActionPage(props: HttpProviderActionPageProps) {
  const { action, templateRef } = props;
  // the values the page opens with; a save makes the saved values the form's own, not a refetched action's
  const [initialValues] = useState<TemplateActionFormValues>(() => ({
    name: action?.name ?? "",
    http_action_provider: action?.http_action_provider ?? {
      template: templateRef,
    },
  }));
  return (
    <FormProvider initialValues={initialValues} onSubmit={_.noop}>
      <HttpProviderActionForm {...props} />
    </FormProvider>
  );
}

function HttpProviderActionForm({
  action,
  templateRef,
  apps,
  tabSegment,
}: HttpProviderActionPageProps) {
  usePageTitle(action?.name ?? t`New HTTP action`);
  const access = useHttpActionAccess(action);
  const {
    data: providers,
    isSuccess: hasProviders,
    isLoading: isLoadingProviders,
    error: providersError,
  } = useListActionProvidersQuery();
  const found = findProviderTemplate(providers ?? [], templateRef);
  const { values } = useFormikContext<TemplateActionFormValues>();
  const form = useTemplateActionForm(action, found?.template);
  const { draft, testBlocker } = form;
  const [testState, setTestState] = useState<HttpActionTestState>({
    values: {},
  });
  const testTarget = useMemo<HttpActionTestTarget | undefined>(
    () =>
      testBlocker === undefined && draft !== undefined
        ? { action: draft }
        : undefined,
    [testBlocker, draft],
  );
  const definition = values.http_action_provider;
  const templateCache = found?.template.response.cache;

  const newTemplateRef = action === undefined ? templateRef : undefined;
  const tabs = action === undefined ? NEW_ACTION_TABS : SAVED_ACTION_TABS;
  const tab = getHttpActionPageTab(tabSegment, tabs);
  if (tab === undefined) {
    return (
      <Navigate
        to={getHttpActionPageTabUrl(action?.id, "definition", newTemplateRef)}
        replace
      />
    );
  }

  if (action === undefined && hasProviders && found === undefined) {
    return (
      <Center h="100%">
        <LoadingAndErrorWrapper
          error={t`The template ${templateRef} doesn't exist.`}
        />
      </Center>
    );
  }

  const providersLoader = (
    <LoadingAndErrorWrapper
      loading={isLoadingProviders}
      error={providersError}
    />
  );

  return (
    <HttpActionPageFrame
      action={action}
      apps={apps}
      tabs={tabs}
      tab={tab}
      newTemplateRef={newTemplateRef}
      access={access}
      form={form}
      isTurningCacheOff={
        isActionCaching(found?.template, action) &&
        definition.cache === false &&
        apps.length > 0
      }
      banners={
        action?.status?.status === "broken" && (
          <HttpProviderActionBrokenBanner
            templateRef={templateRef}
            isTemplateUnknown={hasProviders && found === undefined}
            reasons={action.status.reasons}
          />
        )
      }
    >
      <HttpActionFormFields errors={form.errors} readOnly={access.readOnly}>
        {match(tab)
          .with("definition", () => {
            if (found === undefined) {
              return hasProviders ? (
                <UnknownTemplateSection templateRef={templateRef} />
              ) : (
                providersLoader
              );
            }
            return (
              <TemplateActionDefinition
                provider={found.provider}
                template={found.template}
                action={action}
                resolution={form.resolution}
                isDirty={form.isDirty}
              />
            );
          })
          .with("test", () =>
            hasProviders ? (
              <HttpActionTestPanel
                parameters={(found?.template.parameters ?? []).map(
                  (parameter) =>
                    narrowParameter(
                      parameter,
                      definition.parameters?.[parameter.slug],
                    ),
                )}
                target={testTarget}
                // a template action can't override the response, so its template's conditions are its own
                failureWhen={getEffectiveFailureWhen(
                  found?.template.request.body?.type,
                  found?.template.response.failure_when,
                )}
                blocker={testBlocker}
                isCaching={
                  templateCache !== undefined && definition.cache !== false
                }
                state={testState}
                onStateChange={setTestState}
              />
            ) : (
              providersLoader
            ),
          )
          .otherwise(() => (
            <HttpActionUsedBy apps={apps} />
          ))}
      </HttpActionFormFields>
    </HttpActionPageFrame>
  );
}

type UnknownTemplateSectionProps = {
  templateRef: string;
};

function UnknownTemplateSection({ templateRef }: UnknownTemplateSectionProps) {
  return (
    <TitleSection label={t`Template`} withCard={false} asRegion>
      <Card withBorder>
        <Code>{templateRef}</Code>
      </Card>
    </TitleSection>
  );
}

type HttpProviderActionBrokenBannerProps = {
  templateRef: string;
  isTemplateUnknown: boolean;
  reasons: string[];
};

function HttpProviderActionBrokenBanner({
  templateRef,
  isTemplateUnknown,
  reasons,
}: HttpProviderActionBrokenBannerProps) {
  const applicationName = useSelector(getApplicationName);

  return (
    <Alert
      variant="light"
      color="error"
      icon={<Icon name="warning" />}
      title={t`This action is broken`}
    >
      <Stack gap="xs">
        {isTemplateUnknown ? (
          <Text>{t`The template ${templateRef} is unknown to this ${applicationName}.`}</Text>
        ) : (
          reasons.map((reason) => <Text key={reason}>{reason}</Text>)
        )}
        <Text>{t`To fix it, choose a valid template in git, or archive the action.`}</Text>
      </Stack>
    </Alert>
  );
}
