import { useMemo, useState } from "react";
import { match } from "ts-pattern";
import { t } from "ttag";
import _ from "underscore";

import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { TitleSection } from "metabase/common/data-studio/components/TitleSection";
import { usePageTitle } from "metabase/hooks/use-page-title";
import { useSelector } from "metabase/redux";
import { Navigate } from "metabase/router";
import { getApplicationName } from "metabase/selectors/whitelabel";
import { Alert, Card, Center, Code, Icon, Stack, Text } from "metabase/ui";
import { useListActionProvidersQuery } from "metabase-enterprise/api";
import type {
  DataApp,
  HttpProviderAction,
  ResolvedHttpAction,
} from "metabase-types/api";

import { HttpActionCacheClearButton } from "../../components/HttpActionCache";
import {
  HttpActionTestPanel,
  type HttpActionTestState,
  type HttpActionTestTarget,
  getProviderActionTestParameters,
} from "../../components/HttpActionTestPanel";
import {
  TemplateActionDefinition,
  TemplateActionDetachModal,
} from "../../components/TemplateActionDefinition";
import { getHttpActionSaveErrors } from "../../hooks/use-http-action-draft";
import {
  type HttpProviderActionResolution,
  useHttpProviderActionDraft,
} from "../../hooks/use-http-provider-action-draft";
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
export function HttpProviderActionPage({
  action,
  templateRef,
  apps,
  tabSegment,
}: HttpProviderActionPageProps) {
  usePageTitle(action?.name ?? t`New HTTP action`);
  const access = useHttpActionAccess(action);
  const { readOnly } = access;
  const {
    data: providers,
    isSuccess: hasProviders,
    isLoading: isLoadingProviders,
    error: providersError,
  } = useListActionProvidersQuery();
  const found = findProviderTemplate(providers ?? [], templateRef);
  const { draft, definition, errors, testBlocker, resolution, ...draftState } =
    useHttpProviderActionDraft({
      getInitialDraft: () => ({
        name: action?.name ?? "",
        definition: action?.http_action_provider ?? { template: templateRef },
      }),
      stored: action?.http_action_provider,
      template: found?.template,
    });
  const [testState, setTestState] = useState<HttpActionTestState>({
    values: {},
  });
  const [detachingResolved, setDetachingResolved] =
    useState<ResolvedHttpAction>();
  const testTarget = useMemo<HttpActionTestTarget | undefined>(
    () =>
      testBlocker === undefined
        ? {
            action: {
              type: "http_action_provider",
              http_action_provider: definition,
            },
          }
        : undefined,
    [testBlocker, definition],
  );

  // a template without a cache keeps no result, whatever the action's `cache` says
  const templateCache = found?.template.response.cache;
  const isSavedActionCaching =
    templateCache !== undefined &&
    action !== undefined &&
    action.http_action_provider.cache !== false;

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
  const { setDraft, isDirty } = draftState;

  return (
    <HttpActionPageFrame
      {...draftState}
      action={action}
      apps={apps}
      tabs={tabs}
      tab={tab}
      newTemplateRef={newTemplateRef}
      access={access}
      draft={draft}
      errors={errors}
      isTurningCacheOff={
        isSavedActionCaching && definition.cache === false && apps.length > 0
      }
      getDefinitionBody={() => ({
        type: "http_action_provider",
        http_action_provider: definition,
      })}
      banners={
        action?.status?.status === "broken" && (
          <HttpProviderActionBrokenBanner
            templateRef={templateRef}
            isTemplateUnknown={hasProviders && found === undefined}
            reasons={action.status.reasons}
          />
        )
      }
      modals={
        action !== undefined &&
        detachingResolved !== undefined && (
          <TemplateActionDetachModal
            action={action}
            resolved={detachingResolved}
            onClose={() => setDetachingResolved(undefined)}
          />
        )
      }
    >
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
              definition={draft.definition}
              resolution={resolution}
              resolveBlocker={testBlocker}
              errors={errors}
              readOnly={readOnly}
              cacheActions={
                action !== undefined &&
                isSavedActionCaching && (
                  <HttpActionCacheClearButton
                    actionId={action.id}
                    invalidatedAt={action.cache_invalidated_at}
                  />
                )
              }
              detach={
                action !== undefined && !readOnly
                  ? {
                      blocker: getDetachBlocker(
                        isDirty,
                        resolution,
                        testBlocker,
                      ),
                      onDetach: () =>
                        setDetachingResolved(
                          resolution.isCurrent
                            ? resolution.resolved
                            : undefined,
                        ),
                    }
                  : undefined
              }
              onChange={(nextDefinition) =>
                setDraft((current) => ({
                  ...current,
                  definition: nextDefinition,
                }))
              }
            />
          );
        })
        .with("test", () =>
          hasProviders ? (
            <HttpActionTestPanel
              parameters={getProviderActionTestParameters(
                found?.template,
                definition,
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
    </HttpActionPageFrame>
  );
}

/** Why the saved, unchanged action can't be detached yet; undefined when it can. */
function getDetachBlocker(
  isDirty: boolean,
  { isCurrent, error }: HttpProviderActionResolution,
  resolveBlocker: string | undefined,
): string | undefined {
  if (isDirty) {
    return t`Save or discard your changes to detach.`;
  }
  if (resolveBlocker !== undefined) {
    return resolveBlocker;
  }
  if (error !== undefined) {
    return _.isEmpty(getHttpActionSaveErrors(error))
      ? t`The request couldn't be resolved, so the action can't be detached.`
      : t`Fix what's marked to detach.`;
  }
  return isCurrent ? undefined : t`Wait for the request to resolve.`;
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
