import { match } from "ts-pattern";
import { t } from "ttag";

import { Link } from "metabase/common/components/Link";
import { PillTabNavigation } from "metabase/common/components/PillTabNavigation";
import { DataStudioBreadcrumbs } from "metabase/common/data-studio/components/DataStudioBreadcrumbs";
import { DependencyGraphTab } from "metabase/common/data-studio/components/DependencyGraphTab";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import {
  PaneHeader,
  PanelHeaderTitle,
} from "metabase/common/data-studio/components/PaneHeader";
import { usePageTitle } from "metabase/hooks/use-page-title";
import { PLUGIN_DEPENDENCIES } from "metabase/plugins";
import { useSelector } from "metabase/redux";
import { Navigate, useParams } from "metabase/router";
import { getApplicationName } from "metabase/selectors/whitelabel";
import { Alert, Group, Icon } from "metabase/ui";
import * as Urls from "metabase/urls";
import type { HttpService } from "metabase-types/api";

import { HttpActionStatusBadge } from "../../components/HttpActionStatusBadge";
import { HttpServiceDefinition } from "../../components/HttpServiceDefinition";
import { HTTP_SERVICE_ICON_NAME, getTabOfSegment } from "../../utils";
import { RouteServiceGate } from "../HttpRequestValuePage/use-route-service";

import { ServiceSecretList, ServiceVariableList } from "./ServiceValueLists";

type ServicePageTab = "definition" | Urls.DataStudioServiceTab;

const SERVICE_TABS: ServicePageTab[] = ["definition", "secrets", "variables"];

/** The page of the service at `:serviceId`, on the tab of the optional `:tab` segment. */
export function HttpServicePage() {
  const params = useParams<{ tab?: string }>();
  return (
    <RouteServiceGate>
      {(service) => (
        <ServicePage
          key={service.id}
          service={service}
          tabSegment={params.tab}
        />
      )}
    </RouteServiceGate>
  );
}

type ServicePageProps = {
  service: HttpService;
  tabSegment: string | undefined;
};

/**
 * A service's header, with its name and status; its Definition tab, read-only; its Secrets and Variables tabs, whose
 * values this instance sets; and, with the dependencies feature, its Dependencies tab, which shows it in the dependency
 * graph.
 */
function ServicePage({ service, tabSegment }: ServicePageProps) {
  usePageTitle(service.name);
  const tabs: ServicePageTab[] = PLUGIN_DEPENDENCIES.isEnabled
    ? [...SERVICE_TABS, "dependencies"]
    : SERVICE_TABS;
  const getTabUrl = (tab: ServicePageTab) =>
    Urls.dataStudioService(service.id, tab === "definition" ? undefined : tab);

  const tab = getTabOfSegment(tabSegment, tabs);
  if (tab === undefined) {
    return <Navigate to={getTabUrl("definition")} replace />;
  }

  return (
    <PageContainer data-testid="http-service-page" gap="xl">
      <PaneHeader
        title={
          <Group gap="sm" wrap="nowrap">
            <PanelHeaderTitle>{service.name}</PanelHeaderTitle>
            <HttpActionStatusBadge
              status={{
                status: service.status,
                reasons: service.status_reasons,
              }}
            />
          </Group>
        }
        icon={HTTP_SERVICE_ICON_NAME}
        tabs={
          <PillTabNavigation
            tabs={tabs.map((other) => ({
              label: getTabLabel(other),
              to: getTabUrl(other),
            }))}
          />
        }
        breadcrumbs={
          <DataStudioBreadcrumbs>
            <Link to={Urls.dataStudioServices()}>{t`Services`}</Link>
            {service.name}
          </DataStudioBreadcrumbs>
        }
        data-testid="http-service-header"
      />
      {match(tab)
        .with("definition", () => <ServiceDefinition service={service} />)
        .with("secrets", () => <ServiceSecretList service={service} />)
        .with("variables", () => <ServiceVariableList service={service} />)
        .with("dependencies", () => (
          <DependencyGraphTab
            baseUrl={getTabUrl("dependencies")}
            entry={{ id: service.id, type: "http-action-service" }}
          />
        ))
        .exhaustive()}
    </PageContainer>
  );
}

/**
 * The read-only definition of `service`, below where it comes from: Metabase for a built-in, the synced repository for
 * a custom one.
 */
function ServiceDefinition({ service }: { service: HttpService }) {
  const applicationName = useSelector(getApplicationName);
  const isBuiltin = service.builtin !== null && service.builtin !== undefined;

  return (
    <>
      <Alert
        variant="light"
        icon={<Icon name="info" />}
        title={isBuiltin ? t`Built-in service` : t`Synced service`}
        flex="none"
      >
        {isBuiltin
          ? t`It ships with ${applicationName} and can't be changed.`
          : t`It's defined in the synced repository and can only be changed there.`}
      </Alert>
      <HttpServiceDefinition service={service} />
    </>
  );
}

function getTabLabel(tab: ServicePageTab): string {
  return match(tab)
    .with("definition", () => t`Definition`)
    .with("secrets", () => t`Secrets`)
    .with("variables", () => t`Variables`)
    .with("dependencies", () => t`Dependencies`)
    .exhaustive();
}
