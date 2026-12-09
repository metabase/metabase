import type { FormikHelpers } from "formik";
import { type ReactNode, useCallback, useRef, useState } from "react";
import { t } from "ttag";

import { LeaveRouteConfirmModal } from "metabase/common/components/LeaveConfirmModal";
import { Link } from "metabase/common/components/Link";
import { DataStudioBreadcrumbs } from "metabase/common/data-studio/components/DataStudioBreadcrumbs";
import { MoreMenuButton } from "metabase/common/data-studio/components/MoreMenuButton";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import {
  PaneHeader,
  PaneHeaderActions,
  PanelHeaderTitle,
} from "metabase/common/data-studio/components/PaneHeader";
import { useMetadataToasts } from "metabase/common/hooks";
import {
  type EntityDetailTabUrls,
  EntityDetailTabs,
} from "metabase/data-studio/common/components/EntityDetailTabs";
import {
  Form,
  FormErrorMessage,
  FormProvider,
  type ValidationSchema,
} from "metabase/forms";
import { usePageTitle } from "metabase/hooks/use-page-title";
import { PLUGIN_DEPENDENCIES } from "metabase/plugins";
import { type Location, Navigate, useNavigate } from "metabase/router";
import { Card, Icon, Menu, Stack } from "metabase/ui";
import * as Urls from "metabase/urls";
import type { HttpService } from "metabase-types/api";

import {
  HttpRequestNameInput,
  HttpRequestValueDeleteModal,
  type HttpRequestValueKind,
  type StoredHttpRequestValue,
  getHttpRequestValueCopy,
  getHttpRequestValueUrls,
} from "../../components/HttpRequestValueTable";
import { SHORT_INPUT_WIDTH } from "../../utils";

/** The form of a secret or a variable, which its kind's page gives. */
export type HttpRequestValueForm<Values, Stored> = {
  initialValues: Values;
  validationSchema: ValidationSchema<Values>;
  /** Creates or updates the value, and resolves to it as stored. */
  submit: (values: Values) => Promise<Stored>;
  /** What the form holds once `saved` is. */
  getValues: (saved: Stored) => Values;
};

type HttpRequestValuePageProps<Values, Stored> = {
  kind: HttpRequestValueKind;
  /** The service the value belongs to. */
  service: HttpService;
  /** The value the page edits; undefined on the page that creates one. */
  stored: Stored | undefined;
  /** The URL's `:tab` segment. */
  tabSegment: string | undefined;
  form: HttpRequestValueForm<Values, Stored>;
  onDelete: (stored: Stored) => Promise<unknown>;
  /** The fields under the name. */
  children: ReactNode;
};

/**
 * The page of a secret or a variable of a service, or of a new one: its Definition tab edits it with Save and Cancel in
 * the header. Once it's stored, set or not, its Dependencies tab shows the actions that use it in the dependency graph,
 * and once it's set, its menu deletes it. Another `:tab` segment redirects to the Definition tab. The form stays mounted across the tabs, so moving
 * between them keeps a draft, and leaving the page with one asks first.
 */
export function HttpRequestValuePage<
  Values extends { name: string },
  Stored extends StoredHttpRequestValue,
>({
  kind,
  service,
  stored,
  tabSegment,
  form,
  onDelete,
  children,
}: HttpRequestValuePageProps<Values, Stored>) {
  const copy = getHttpRequestValueCopy(kind);
  const urls = getHttpRequestValueUrls(kind, service.id);
  const title = stored?.name ?? copy.newLabel;
  usePageTitle(title);
  const { sendSuccessToast } = useMetadataToasts();
  const navigate = useNavigate();
  const isLeavingRef = useRef(false);
  const [isDeleting, setIsDeleting] = useState(false);
  const tabUrls: EntityDetailTabUrls =
    stored === undefined
      ? { definition: urls.create() }
      : {
          definition: urls.page(stored.id),
          dependencies: urls.page(stored.id, "dependencies"),
        };
  const hasDependenciesTab =
    PLUGIN_DEPENDENCIES.isEnabled && tabUrls.dependencies !== undefined;

  const isLocationAllowed = useCallback(
    (location?: Location) =>
      location === undefined ||
      isLeavingRef.current ||
      location.pathname === tabUrls.definition ||
      location.pathname === tabUrls.dependencies,
    [tabUrls.definition, tabUrls.dependencies],
  );

  const leave = (url: string) => {
    isLeavingRef.current = true;
    navigate(url);
  };

  if (
    tabSegment !== undefined &&
    !(tabSegment === "dependencies" && hasDependenciesTab)
  ) {
    return <Navigate to={tabUrls.definition} replace />;
  }

  const handleSubmit = async (
    values: Values,
    helpers: FormikHelpers<Values>,
  ) => {
    const saved = await form.submit(values);
    sendSuccessToast(stored === undefined ? copy.created : copy.updated);
    if (stored === undefined) {
      leave(urls.page(saved.id));
    } else {
      helpers.resetForm({ values: form.getValues(saved) });
    }
  };

  return (
    <FormProvider
      initialValues={form.initialValues}
      validationSchema={form.validationSchema}
      onSubmit={handleSubmit}
    >
      {({ dirty, isSubmitting, isValid, resetForm, submitForm }) => (
        <>
          <PageContainer data-testid="http-request-value-page" gap="xl">
            <PaneHeader
              title={<PanelHeaderTitle>{title}</PanelHeaderTitle>}
              icon={copy.icon}
              menu={
                stored !== undefined &&
                stored.set && (
                  <Menu position="bottom-start">
                    <Menu.Target>
                      <MoreMenuButton aria-label={t`${stored.name} options`} />
                    </Menu.Target>
                    <Menu.Dropdown>
                      <Menu.Item
                        leftSection={<Icon name="trash" />}
                        onClick={() => setIsDeleting(true)}
                      >
                        {t`Delete`}
                      </Menu.Item>
                    </Menu.Dropdown>
                  </Menu>
                )
              }
              tabs={<EntityDetailTabs urls={tabUrls} />}
              actions={
                <PaneHeaderActions
                  isValid={isValid}
                  isDirty={dirty || stored === undefined}
                  isSaving={isSubmitting}
                  alwaysVisible={stored === undefined}
                  onSave={submitForm}
                  onCancel={() =>
                    stored === undefined ? navigate(urls.list) : resetForm()
                  }
                />
              }
              breadcrumbs={
                <DataStudioBreadcrumbs>
                  <Link to={Urls.dataStudioServices()}>{t`Services`}</Link>
                  <Link to={urls.list}>{service.name}</Link>
                  {title}
                </DataStudioBreadcrumbs>
              }
              data-testid="http-request-value-header"
            />
            {stored !== undefined && tabSegment === "dependencies" ? (
              <PLUGIN_DEPENDENCIES.DependencyGraphPageContext.Provider
                value={{
                  baseUrl: tabUrls.dependencies,
                  defaultEntry: { id: stored.id, type: `http-action-${kind}` },
                }}
              >
                <Card p={0} withBorder flex={1}>
                  <PLUGIN_DEPENDENCIES.DependencyGraphPage />
                </Card>
              </PLUGIN_DEPENDENCIES.DependencyGraphPageContext.Provider>
            ) : (
              <Form>
                <Stack gap="lg" w={SHORT_INPUT_WIDTH}>
                  <HttpRequestNameInput
                    kind={kind}
                    isNew={stored === undefined}
                  />
                  {children}
                  <FormErrorMessage />
                </Stack>
              </Form>
            )}
          </PageContainer>
          {stored !== undefined && isDeleting && (
            <HttpRequestValueDeleteModal
              stored={stored}
              onDelete={onDelete}
              onDeleted={() => leave(urls.list)}
              onClose={() => setIsDeleting(false)}
            />
          )}
          <LeaveRouteConfirmModal
            isEnabled={dirty && !isSubmitting}
            isLocationAllowed={isLocationAllowed}
          />
        </>
      )}
    </FormProvider>
  );
}
